package dev.deepu.fast.core.present

import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.markdown.StreamingParser

internal class WindowCaps(val rows: Int, val bytes: Long) {
  companion object {
    val Foreground = WindowCaps(32, 384L * 1024)
    val Retained = WindowCaps(8, 96L * 1024)
  }
}

internal class LaneParse(val key: String, val source: TextChunks)

internal class MarkdownWindow {
  private sealed interface Entry {
    val source: TextChunks
    val cost: Long

    class Parsed(override val source: TextChunks, val doc: StreamingMarkdown) : Entry {
      constructor(doc: StreamingMarkdown) : this(doc.source, doc)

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
  private var entriesBytes = 0L
  private var parsedCount = 0
  private var firstKey: String? = null
  private var lastKey: String? = null
  private var lastFirst = -1
  private var direction = 0
  private var laneAsked: LaneParse? = null
  private var laneAppended = 0
  private var laneLineage = false
  private var wanted: Set<String> = emptySet()

  var caps: WindowCaps = WindowCaps.Foreground

  var streamingKey: String? = null
    private set
  private var streamingSource: TextChunks? = null
  private var streaming: StreamingMarkdown? = null
  private var streamingCost = 0L

  private var appended = 0
  private var lineage = false

  private var slicedText: TextChunks? = null
  private var sliced = ""

  val parsedRows: Int
    get() = parsedCount + if (streaming != null) 1 else 0

  val bytes: Long
    get() = entriesBytes + if (streaming != null) streamingCost else 0L

  fun exceedsCap(): Boolean = bytes > caps.bytes || parsedRows > caps.rows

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

  fun grew(key: String, chars: Int) {
    if (key == streamingKey) appended += chars
    if (key == laneAsked?.key) laneAppended += chars
  }

  fun rebuilt() {
    lineage = false
    laneLineage = false
  }

  fun isWanted(key: String): Boolean = key in wanted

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

  fun patched(key: String, text: TextChunks, wanted: Boolean): List<MdBlock>? {
    if (!wanted) {
      if (key == streamingKey) dropStreaming()
      removeEntry(key)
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

  fun refit(rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    if (!exceedsCap()) return rows
    val fit = fitting(rows, index)
    wanted = fit
    return evict(rows, index, fit)
  }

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
        lineage = true
        appended = 0
        if (streaming != null) used += streamingCost
        out = attach(out, at, row, streaming?.blocks)
        continue
      }
      if (key == streamingKey && streaming != null && streamingSource != null && extendsPrefix(text, streamingSource!!)) {
        val delta = text.length - streamingSource!!.length
        if (delta == 0) {
          lineage = true
          appended = 0
          used += streamingCost
          out = attach(out, at, row, streaming?.blocks)
          continue
        }
        if (delta <= INLINE_ROW_CHARS && parsedChars < INLINE_TURN_CHARS) {
          parsedChars += delta
          val doc = StreamingParser.append(streaming!!, text)
          val shown = doc?.takeIf { used + it.cost <= caps.bytes }
          if (shown != null) used += shown.cost
          stream(key, text, shown, doc?.cost ?: 0L, 0, true)
          out = attach(out, at, row, shown?.blocks)
          continue
        }
      }
      val entry = entries[key]
      if (entry != null && (entry.source === text || entry.source.sameText(text))) {
        when (entry) {
          is Entry.Rejected -> {
            if (entry.source !== text) entries[key] = Entry.Rejected(text)
            out = attach(out, at, row, null)
            continue
          }
          is Entry.Parsed -> {
            if (used + entry.cost <= caps.bytes) {
              entries.remove(key)
              entries[key] = if (entry.source === text) entry else Entry.Parsed(text, entry.doc)
              used += entry.cost
              out = attach(out, at, row, entry.doc.blocks)
            } else {
              putEntry(key, Entry.Measured(text, entry.cost))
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
        if (key == streamingKey || isStreamingRow(row)) {
          stream(key, text, shown, doc?.cost ?: 0L, 0, true)
        } else {
          putEntry(key, remembered(text, doc, shown))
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
    if (key == streamingKey || (descends && since > 0) || isStreamingRow(row)) {
      val cost = current?.cost ?: 0L
      stream(key, text, current?.takeIf { cost <= caps.bytes }, cost, pending, descends)
      val fit = fitting(rows, index)
      if (key !in fit) {
        if (streaming != null) dropStreaming()
        return rows
      }
      wanted = fit
      val out = if (exceedsCap()) evict(rows, index, fit) else rows
      return attach(out, at, out[at], streaming?.blocks)
    }
    putEntry(key, remembered(text, current, null))
    if (current == null) return rows
    val fit = fitting(rows, index)
    if (key !in fit) return rows
    putEntry(key, Entry.Parsed(current))
    wanted = fit
    val out = if (exceedsCap()) evict(rows, index, fit) else rows
    return attach(out, at, out[at], current.blocks)
  }

  fun retain(rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    caps = WindowCaps.Retained
    laneAsked = null
    laneLineage = false
    laneAppended = 0
    sliced = ""
    slicedText = null
    if (rows.isNotEmpty() && index.isEmpty()) return rows
    val fit = fitting(rows, index)
    wanted = fit
    var out = rows
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val (key, entry) = iterator.next()
      if (key in fit) continue
      if (entry is Entry.Parsed) {
        entriesBytes -= entry.cost
        parsedCount--
      }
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

  fun clear(rows: ChunkedList<FeedRow>, index: Map<String, Int>): ChunkedList<FeedRow> {
    laneAsked = null
    laneLineage = false
    laneAppended = 0
    sliced = ""
    slicedText = null
    wanted = emptySet()
    var out = rows
    if (entries.isNotEmpty()) {
      for ((key, entry) in entries) if (entry is Entry.Parsed) out = strip(out, index, key)
      entries.clear()
      entriesBytes = 0L
      parsedCount = 0
    }
    val streamingRow = streamingKey
    if (streamingRow != null) {
      dropStreaming()
      out = strip(out, index, streamingRow)
    }
    return out
  }

  fun retireParse(key: String, source: TextChunks) {
    if (laneAsked?.key == key && laneAsked?.source === source) {
      laneAsked = null
      laneLineage = false
      laneAppended = 0
    }
  }

  fun lanePending(): Boolean = laneAsked != null

  private fun extendsPrefix(current: TextChunks, previous: TextChunks): Boolean {
    if (current === previous) return true
    if (current.length < previous.length) return false
    val prevChunks = previous.chunks
    if (current.chunks.size < prevChunks.size) return false
    for (i in prevChunks.indices) {
      if (current.chunks[i] !== prevChunks[i] && current.chunks[i] != prevChunks[i]) return false
    }
    if (previous.tail.isEmpty()) return true
    val from = previous.length - previous.tail.length
    return current.slice(from, previous.length) == previous.tail
  }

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
      removeEntry(key)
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
    streaming?.let { putEntry(old, Entry.Parsed(it)) }
  }

  private fun putEntry(key: String, entry: Entry) {
    val previous = entries.put(key, entry)
    if (previous is Entry.Parsed) {
      entriesBytes -= previous.cost
      parsedCount--
    }
    if (entry is Entry.Parsed) {
      entriesBytes += entry.cost
      parsedCount++
    }
  }

  private fun removeEntry(key: String) {
    val previous = entries.remove(key)
    if (previous is Entry.Parsed) {
      entriesBytes -= previous.cost
      parsedCount--
    }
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
        entriesBytes -= entry.cost
        parsedCount--
        iterator.remove()
        out = strip(out, index, key)
      } else if (index[key]?.let { textOf(out[it]) }?.let { it === entry.source || it.sameText(entry.source) } != true) {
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
    if (entry != null && (entry.source === text || entry.source.sameText(text))) return entry.cost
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

    fun isStreamingRow(row: FeedRow): Boolean =
      when (row) {
        is AssistantMessageRow -> row.streaming
        is PlanRow -> row.streaming
        else -> false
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
