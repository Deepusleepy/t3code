package dev.deepu.fast.core.present

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable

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
    val bytes: Long

    class Parsed(val doc: StreamingMarkdown) : Entry {
      override val source: TextChunks
        get() = doc.source

      override val bytes: Long = MarkdownCost.of(doc)
    }

    class Plain(override val source: TextChunks) : Entry {
      override val bytes: Long
        get() = 0
    }
  }

  private val entries = LinkedHashMap<String, Entry>()
  private var firstKey: String? = null
  private var lastKey: String? = null
  private var lastFirst = -1
  private var direction = 0
  private var laneAsked: LaneParse? = null
  private var wanted: Set<String> = emptySet()

  var caps: WindowCaps = WindowCaps.Foreground

  /** The row that streamed last, and its parse while it is wanted. */
  var streamingKey: String? = null
    private set
  private var streaming: StreamingMarkdown? = null

  /** Chars appended to the streaming row since [streaming] was built, counted from the deltas that reached it. */
  private var appended = 0
  private var lineage = false

  val parsedRows: Int
    get() = entries.values.count { it is Entry.Parsed } + if (streaming != null) 1 else 0

  val bytes: Long
    get() {
      var sum = streaming?.let(MarkdownCost::of) ?: 0L
      for (entry in entries.values) sum += entry.bytes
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
  }

  /** The structural derive rebuilt the rows: lineage of the streaming row is no longer provable. */
  fun rebuilt() {
    lineage = false
  }

  /** Whether [key] was among the rows that fit when the window was last applied. */
  fun isWanted(key: String): Boolean = key in wanted

  /** Whether the streaming row can be patched on the socket reader: a provable append to an open block no longer than [limit], or a short row. */
  fun patchesInline(key: String, text: TextChunks, limit: Int, fenceLimit: Int): Boolean {
    if (text.length <= limit) return true
    val doc = streaming ?: return false
    if (key != streamingKey || !lineage || doc.source.length + appended != text.length) return false
    if (doc.openFence && doc.open.length > fenceLimit) {
      val added = text.slice(doc.source.length, text.length)
      if (added.contains("```") || added.contains("~~~")) return false
    }
    return doc.open.length + appended <= limit
  }

  /** The blocks a patched row gets: an append when its lineage holds, else a full parse. */
  fun patched(key: String, text: TextChunks, wanted: Boolean): List<MdBlock>? {
    if (!wanted) {
      if (key == streamingKey) dropStreaming()
      entries.remove(key)
      return null
    }
    val previous = streaming
    val doc =
      if (previous != null && key == streamingKey && lineage && previous.source.length + appended == text.length) StreamingParser.append(previous, text)
      else StreamingParser.parse(text)
    if (key != streamingKey) {
      streamingKey?.let { old -> streaming?.let { entries[old] = Entry.Parsed(it) } }
      entries.remove(key)
    }
    streamingKey = key
    streaming = doc
    appended = 0
    lineage = doc != null
    return doc?.blocks
  }

  /**
   * Attaches parses to the wanted rows that fit and drops them from the rest. Rows up to
   * [INLINE_ROW_CHARS] are parsed here until [INLINE_TURN_CHARS] were parsed in this turn; the rest
   * go to the lane, one at a time, through [lane].
   */
  fun apply(rows: ChunkedList<FeedRow>, index: Map<String, Int>, lane: (LaneParse) -> Unit): ChunkedList<FeedRow> {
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
    var parsedChars = 0
    var next: LaneParse? = null
    for (key in fit) {
      val at = index[key] ?: continue
      val row = out[at]
      val text = textOf(row) ?: continue
      val held = streaming
      if (key == streamingKey && held != null && held.source === text) {
        out = attach(out, at, row, held.blocks)
        continue
      }
      val entry = entries[key]
      if (entry != null && entry.source === text) {
        entries.remove(key)
        entries[key] = entry
        out = attach(out, at, row, (entry as? Entry.Parsed)?.doc?.blocks)
        continue
      }
      if (text.length <= INLINE_ROW_CHARS && parsedChars < INLINE_TURN_CHARS) {
        parsedChars += text.length
        val doc = StreamingParser.parse(text)
        if (key == streamingKey) {
          streaming = doc
          appended = 0
          lineage = doc != null
        } else {
          entries[key] = if (doc == null) Entry.Plain(text) else Entry.Parsed(doc)
        }
        out = attach(out, at, row, doc?.blocks)
      } else if (next == null && laneAsked == null) {
        next = LaneParse(key, text)
      }
    }
    if (next != null) {
      laneAsked = next
      lane(next)
    }
    return out
  }

  /** A lane parse came back. Applied only while the row still shows that text, is still wanted, and still fits. */
  fun parsed(key: String, source: TextChunks, doc: StreamingMarkdown?, rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    if (laneAsked?.key == key && laneAsked?.source === source) laneAsked = null
    val at = index[key] ?: return rows
    val row = rows[at]
    val text = textOf(row) ?: return rows
    val current =
      when {
        text === source -> doc
        doc != null && key == streamingKey && lineage && source.length + appended == text.length -> StreamingParser.append(doc, text)
        else -> return rows
      }
    val fit = fitting(rows, index)
    if (key !in fit) return rows
    if (current != null && bytesWithout(key) + MarkdownCost.of(current) > caps.bytes) return rows
    if (key == streamingKey) {
      streaming = current
      appended = 0
      lineage = current != null
    } else {
      entries[key] = if (current == null) Entry.Plain(text) else Entry.Parsed(current)
    }
    return attach(rows, at, row, current?.blocks)
  }

  /** Keeps the already-parsed entries nearest the last viewport that fit the retained cap. Never parses or queues lane work. */
  fun retain(rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    caps = WindowCaps.Retained
    laneAsked = null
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
    if (laneAsked?.key == key && laneAsked?.source === source) laneAsked = null
  }

  fun lanePending(): Boolean = laneAsked != null

  private fun dropStreaming() {
    streamingKey = null
    streaming = null
    appended = 0
    lineage = false
  }

  private fun bytesWithout(key: String): Long {
    var sum = if (key != streamingKey) streaming?.let(MarkdownCost::of) ?: 0L else 0L
    for ((held, entry) in entries) if (held != key) sum += entry.bytes
    return sum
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
    val held = streaming
    if (key == streamingKey && held != null) return MarkdownCost.of(held)
    val entry = entries[key]
    if (entry != null && entry.source === text) return entry.bytes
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
        is AssistantMessageRow -> if (row.blocks === blocks) row else AssistantMessageRow(row.key, row.foldKey, row.messageId, row.text, blocks, row.streaming)
        is PlanRow -> if (row.blocks === blocks) row else PlanRow(row.key, row.foldKey, row.itemId, row.text, blocks, row.streaming)
        else -> row
      }
  }
}

/** The heap a parsed row is estimated to hold. Checked against the measured heap by the retention gate. */
internal object MarkdownCost {
  fun of(doc: StreamingMarkdown): Long {
    var sum = doc.source.length * 2L
    for (index in 0 until doc.blocks.size) sum += block(doc.blocks[index])
    return sum
  }

  private fun block(block: MdBlock): Long =
    when (block) {
      is MdParagraph -> inline(block.text)
      is MdHeading -> inline(block.text)
      is MdCode -> block.code.length * 2L + 40L * block.highlights.size
      is MdList -> block.items.sumOf { item -> 96L + item.blocks.sumOf(::block) }
      is MdQuote -> block.blocks.sumOf(::block)
      is MdTable -> 64L * (block.header.size + block.rows.sumOf { it.size }) + block.header.sumOf { it.spans.size * 48L } + block.rows.sumOf { row -> row.sumOf { it.spans.size * 48L } }
      MdRule -> 16L
      is MdImage -> 64L + block.url.length * 2L
    }

  private fun inline(text: MdInline): Long = 96L + 48L * text.spans.size
}
