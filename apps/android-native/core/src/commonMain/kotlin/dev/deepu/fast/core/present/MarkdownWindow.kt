package dev.deepu.fast.core.present

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.model.MdBlock

internal class WindowCaps(val rows: Int, val bytes: Long) {
  companion object {
    val Foreground = WindowCaps(32, 384L * 1024)
    val Retained = WindowCaps(8, 96L * 1024)
  }
}

/** A row the window wants parsed off the owner's turn: too long to parse inline, or past the turn's parse budget. */
internal class LaneParse(val key: String, val source: TextChunks)

/**
 * The rows whose markdown is held parsed: the wanted rows that fit the caps, nearest the viewport
 * first. Every other row renders its text plain. The streaming row's parse is a field beside the
 * map, so a token touches no map.
 */
internal class MarkdownWindow {
  private sealed interface Entry {
    val source: TextChunks
    val cost: Long

    class Parsed(val doc: StreamingMarkdown) : Entry {
      override val source: TextChunks
        get() = doc.source

      override val cost: Long
        get() = doc.cost
    }

    class Rejected(override val source: TextChunks) : Entry {
      override val cost: Long
        get() = 0
    }

    class Measured(override val source: TextChunks, override val cost: Long) : Entry
  }

  private val entries = LinkedHashMap<String, Entry>()
  private var firstKey: String? = null
  private var lastKey: String? = null
  private var lastFirst = -1
  private var direction = 0
  private var laneAsked: LaneParse? = null
  private var laneAppended = 0
  private var laneLineage = false
  private var wanted: Set<String> = emptySet()

  var caps: WindowCaps = WindowCaps.Foreground

  /** The row that streamed last, and its parse while it is wanted. */
  var streamingKey: String? = null
    private set
  private var streamingSource: TextChunks? = null
  private var streaming: StreamingMarkdown? = null
  private var streamingCost = 0L

  /** Chars appended to the streaming row since [streamingSource], counted from the deltas that reached it. */
  private var appended = 0
  private var lineage = false

  private var slicedText: TextChunks? = null
  private var sliced = ""

  val parsedRows: Int
    get() = entries.values.count { it is Entry.Parsed } + if (streaming != null) 1 else 0

  val bytes: Long
    get() {
      var sum = if (streaming != null) streamingCost else 0L
      for (entry in entries.values) if (entry is Entry.Parsed) sum += entry.cost
      return sum
    }

  /** Records the first and last visible rows. Keys that are not rows change nothing. */
  fun viewport(first: String, last: String, index: Map<String, Int>): Boolean {
    val at = index[first] ?: return false
    if (index[last] == null) return false
    if (first == firstKey && last == lastKey) return false
    if (lastFirst >= 0 && at != lastFirst) direction = if (at > lastFirst) 1 else -1
    lastFirst = at
    firstKey = first
    lastKey = last
    return true
  }

  /** A delta of [chars] reached [key]. */
  fun grew(key: String, chars: Int) {
    if (key == streamingKey) appended += chars
    if (key == laneAsked?.key) laneAppended += chars
  }

  /** The structural derive rebuilt the rows: lineage of the streaming row and of the lane's parse is no longer provable. */
  fun rebuilt() {
    lineage = false
    laneLineage = false
  }

  /** Whether [key] was among the rows that fit when the window was last applied. */
  fun isWanted(key: String): Boolean = key in wanted

  /**
   * Whether the streaming row can be patched on the socket reader: a provable append to an open
   * block no longer than [limit] that cannot close a fence longer than [fenceLimit], a row that waits
   * for its lane parse, or a row too short to hold such a fence.
   */
  fun patchesInline(key: String, text: TextChunks, limit: Int, fenceLimit: Int): Boolean {
    if (follows(key, text)) {
      val doc = streaming ?: return true
      val open = doc.openLength + appended
      if (open > limit) return false
      return open <= fenceLimit || !StreamingParser.mayCloseFence(doc, added(text, doc.source.length))
    }
    if (waitsForLane(key)) return true
    return text.length <= fenceLimit
  }

  /** The blocks a patched row gets: an append when its lineage holds, nothing while its parse is on the lane, else a full parse. */
  fun patched(key: String, text: TextChunks, wanted: Boolean): List<MdBlock>? {
    if (!wanted) {
      if (key == streamingKey) dropStreaming()
      entries.remove(key)
      return null
    }
    val follows = follows(key, text)
    if (!follows && waitsForLane(key)) return null
    val previous = streaming
    if (follows && previous == null) {
      stream(key, text, null, streamingCost, 0, true)
      return null
    }
    val doc =
      if (previous != null && follows) {
        StreamingParser.append(previous, text, added(text, previous.source.length))
      } else {
        if (key == laneAsked?.key) laneLineage = false
        StreamingParser.parse(text)
      }
    slicedText = null
    sliced = ""
    stream(key, text, doc?.takeIf { it.cost <= caps.bytes }, doc?.cost ?: 0L, 0, true)
    return streaming?.blocks
  }

  /**
   * Attaches parses to the wanted rows that fit and drops them from the rest. Rows up to
   * [INLINE_ROW_CHARS] are parsed here until [INLINE_TURN_CHARS] were parsed in this turn; the rest
   * go to the lane, one at a time, through [lane]. A parse that turns out bigger than its estimate
   * stays plain and is remembered at its real size, so it is not parsed again for the same text.
   */
  fun apply(rows: ChunkedList<FeedRow>, index: Map<String, Int>, lane: (LaneParse) -> Unit): ChunkedList<FeedRow> {
    val fit = fitting(rows, index)
    wanted = fit
    var out = evict(rows, index, fit)
    var used = 0L
    var parsedChars = 0
    var next: LaneParse? = null
    for (key in fit) {
      val at = index[key] ?: continue
      val row = out[at]
      val text = textOf(row) ?: continue
      if (key == streamingKey && streamingSource === text) {
        if (streaming != null) used += streamingCost
        out = attach(out, at, row, streaming?.blocks)
        continue
      }
      val entry = entries[key]
      if (entry != null && entry.source === text) {
        when (entry) {
          is Entry.Rejected -> {
            out = attach(out, at, row, null)
            continue
          }
          is Entry.Parsed -> {
            if (used + entry.cost <= caps.bytes) {
              entries.remove(key)
              entries[key] = entry
              used += entry.cost
              out = attach(out, at, row, entry.doc.blocks)
            } else {
              entries[key] = Entry.Measured(text, entry.cost)
              out = attach(out, at, row, null)
            }
            continue
          }
          is Entry.Measured -> Unit
        }
      }
      if (text.length <= INLINE_ROW_CHARS && parsedChars < INLINE_TURN_CHARS) {
        parsedChars += text.length
        val doc = StreamingParser.parse(text)
        val shown = doc?.takeIf { used + it.cost <= caps.bytes }
        if (shown != null) used += shown.cost
        if (key == streamingKey) {
          stream(key, text, shown, doc?.cost ?: 0L, 0, true)
        } else {
          entries[key] = remembered(text, doc, shown)
        }
        out = attach(out, at, row, shown?.blocks)
      } else if (next == null && laneAsked == null) {
        next = LaneParse(key, text)
      }
    }
    if (next != null) {
      laneAsked = next
      laneAppended = 0
      laneLineage = true
      lane(next)
    }
    return out
  }

  /**
   * A lane parse came back. Applied only while it answers the outstanding request, the row still
   * shows that text or text that provably grew from it, and the row still fits at the parse's real
   * size. A result that does not fit is remembered at that size and not asked for again.
   */
  fun parsed(key: String, source: TextChunks, doc: StreamingMarkdown?, rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    val asked = laneAsked
    if (asked == null || asked.key != key || asked.source !== source) return rows
    laneAsked = null
    val descends = laneLineage
    val since = laneAppended
    laneLineage = false
    laneAppended = 0
    val at = index[key] ?: return rows
    val row = rows[at]
    val text = textOf(row) ?: return rows
    val current =
      when {
        text === source -> doc
        doc != null && descends && text.length > source.length && text.length <= source.length + since -> StreamingParser.append(doc, text)
        else -> return rows
      }
    val pending = if (descends) source.length + since - text.length else 0
    if (key == streamingKey || (descends && since > 0)) {
      val cost = current?.cost ?: 0L
      stream(key, text, current?.takeIf { cost <= caps.bytes }, cost, pending, descends)
      return if (key in fitting(rows, index)) attach(rows, at, row, streaming?.blocks) else rows
    }
    entries[key] = remembered(text, current, null)
    if (current == null || key !in fitting(rows, index)) return rows
    entries[key] = Entry.Parsed(current)
    return attach(rows, at, row, current.blocks)
  }

  /** Keeps the already-parsed entries nearest the last viewport that fit the retained cap. Never parses or queues lane work. */
  fun retain(rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    caps = WindowCaps.Retained
    laneAsked = null
    laneLineage = false
    laneAppended = 0
    sliced = ""
    slicedText = null
    val fit = fitting(rows, index)
    wanted = fit
    var out = rows
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val (key, _) = iterator.next()
      if (key in fit) continue
      iterator.remove()
      out = strip(out, index, key)
    }
    val streamingRow = streamingKey
    if (streamingRow != null && streamingRow !in fit) {
      dropStreaming()
      out = strip(out, index, streamingRow)
    }
    return out
  }

  /** Retires an in-flight lane parse whose result arrived while unleased. */
  fun retireParse(key: String, source: TextChunks) {
    if (laneAsked?.key == key && laneAsked?.source === source) {
      laneAsked = null
      laneLineage = false
      laneAppended = 0
    }
  }

  fun lanePending(): Boolean = laneAsked != null

  private fun follows(key: String, text: TextChunks): Boolean {
    val source = streamingSource ?: return false
    return key == streamingKey && lineage && source.length + appended == text.length
  }

  private fun waitsForLane(key: String): Boolean = laneLineage && key == laneAsked?.key

  private fun added(text: TextChunks, from: Int): String {
    if (slicedText !== text || sliced.length != text.length - from) {
      sliced = text.slice(from, text.length)
      slicedText = text
    }
    return sliced
  }

  private fun stream(key: String, source: TextChunks, doc: StreamingMarkdown?, cost: Long, pending: Int, provable: Boolean) {
    if (key != streamingKey) {
      settleStreaming()
      entries.remove(key)
    }
    streamingKey = key
    streamingSource = source
    streaming = doc
    streamingCost = cost
    appended = pending
    lineage = provable
  }

  private fun settleStreaming() {
    val old = streamingKey ?: return
    streaming?.let { entries[old] = Entry.Parsed(it) }
  }

  private fun remembered(text: TextChunks, doc: StreamingMarkdown?, shown: StreamingMarkdown?): Entry =
    when {
      doc == null -> Entry.Rejected(text)
      shown != null -> Entry.Parsed(shown)
      else -> Entry.Measured(text, doc.cost)
    }

  private fun dropStreaming() {
    streamingKey = null
    streamingSource = null
    streaming = null
    streamingCost = 0
    appended = 0
    lineage = false
  }

  private fun evict(rows: ChunkedList<FeedRow>, index: Map<String, Int>, fit: Set<String>): ChunkedList<FeedRow> {
    var out = rows
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val (key, entry) = iterator.next()
      if (key in fit) continue
      if (entry is Entry.Parsed) {
        iterator.remove()
        out = strip(out, index, key)
      } else if (index[key]?.let { textOf(out[it]) } !== entry.source) {
        iterator.remove()
      }
    }
    val streamingRow = streamingKey
    if (streamingRow != null && streamingRow !in fit) {
      dropStreaming()
      out = strip(out, index, streamingRow)
    }
    return out
  }

  private fun strip(rows: ChunkedList<FeedRow>, index: Map<String, Int>, key: String): ChunkedList<FeedRow> {
    val at = index[key] ?: return rows
    val row = rows[at]
    return if (blocksOf(row) == null) rows else rows.set(at, withBlocks(row, null))
  }

  private fun attach(rows: ChunkedList<FeedRow>, at: Int, row: FeedRow, blocks: List<MdBlock>?): ChunkedList<FeedRow> =
    if (blocksOf(row) === blocks) rows else rows.set(at, withBlocks(row, blocks))

  private fun fitting(rows: List<FeedRow>, index: Map<String, Int>): LinkedHashSet<String> {
    val fit = LinkedHashSet<String>()
    if (rows.isEmpty()) return fit
    val first = firstKey?.let(index::get)
    val last = lastKey?.let(index::get)
    val lo: Int
    val hi: Int
    val from: Int
    val to: Int
    if (first == null || last == null) {
      lo = maxOf(0, rows.size - DEFAULT_ROWS)
      hi = rows.size - 1
      from = lo
      to = hi
    } else {
      lo = minOf(first, last)
      hi = maxOf(first, last)
      from = maxOf(0, lo - if (direction < 0) AHEAD_ROWS else BEHIND_ROWS)
      to = minOf(rows.size - 1, hi + if (direction < 0) BEHIND_ROWS else AHEAD_ROWS)
    }
    var count = 0
    var bytes = 0L
    fun take(at: Int): Boolean {
      val row = rows[at]
      val text = textOf(row) ?: return true
      if (row.key in fit) return true
      val estimate = estimate(row.key, text)
      if (estimate > caps.bytes) return true
      if (count >= caps.rows || bytes + estimate > caps.bytes) return false
      fit.add(row.key)
      count++
      bytes += estimate
      return true
    }
    val pinned = streamingKey?.let(index::get)
    if (pinned != null && pinned in from..to && !take(pinned)) return fit
    for (at in hi downTo lo) if (!take(at)) return fit
    var step = 1
    while (hi + step <= to || lo - step >= from) {
      if (hi + step <= to && !take(hi + step)) return fit
      if (lo - step >= from && !take(lo - step)) return fit
      step++
    }
    return fit
  }

  private fun estimate(key: String, text: TextChunks): Long {
    if (key == streamingKey && streamingSource != null) return streamingCost
    val entry = entries[key]
    if (entry != null && entry.source === text) return entry.cost
    return text.length * 4L
  }

  companion object {
    const val DEFAULT_ROWS = 16
    const val AHEAD_ROWS = 12
    const val BEHIND_ROWS = 4
    const val INLINE_ROW_CHARS = 8_192
    const val INLINE_TURN_CHARS = 32_768

    fun textOf(row: FeedRow): TextChunks? =
      when (row) {
        is AssistantMessageRow -> row.text
        is PlanRow -> row.text
        else -> null
      }

    fun blocksOf(row: FeedRow): List<MdBlock>? =
      when (row) {
        is AssistantMessageRow -> row.blocks
        is PlanRow -> row.blocks
        else -> null
      }

    fun withBlocks(row: FeedRow, blocks: List<MdBlock>?): FeedRow =
      when (row) {
        is AssistantMessageRow -> row.withBlocks(blocks)
        is PlanRow -> if (row.blocks === blocks) row else PlanRow(row.key, row.foldKey, row.itemId, row.text, blocks, row.streaming)
        else -> row
      }
  }
}
