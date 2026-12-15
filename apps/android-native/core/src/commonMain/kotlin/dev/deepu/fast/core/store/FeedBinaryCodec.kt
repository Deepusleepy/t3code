package dev.deepu.fast.core.store

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.CodeToken
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.InlineSpan
import dev.deepu.fast.core.model.InlineStyle
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdListItem
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind

internal object FeedBinaryCodec {
  private val DELIVERY = Delivery.entries
  private val FOLD_KIND = FoldKind.entries
  private val WORK_KIND = WorkKind.entries
  private val SUBAGENT_STATUS = SubagentStatus.entries
  private val NOTICE_LEVEL = NoticeLevel.entries
  private val DIVIDER_KIND = DividerKind.entries
  private val INLINE_STYLE = InlineStyle.entries
  private val CODE_TOKEN = CodeToken.entries
  private val ROW_STATUS = RowStatus.entries
  private val HISTORY_STATE = HistoryState.entries
  private val APPROVAL_DECISION = ApprovalDecision.entries

  fun encodeRow(row: FeedRow, writer: BinaryWriter = BinaryWriter()): ByteArray {
    writer.reset()
    writeRow(writer, row)
    return writer.toByteArray()
  }

  fun decodeRow(bytes: ByteArray): FeedRow = readRow(BinaryReader(bytes))

  fun encodeScreen(screen: ScreenCache, writer: BinaryWriter = BinaryWriter()): ByteArray {
    writer.reset()
    writer.str(screen.header.title)
    writer.nullableStr(screen.header.subtitle)
    writer.byte(screen.header.status.ordinal)
    writer.varInt(screen.pending.size)
    for (card in screen.pending) writePendingCard(writer, card)
    writer.byte(screen.history.ordinal)
    writer.nullableStr(screen.modelLabel)
    return writer.toByteArray()
  }

  fun decodeScreen(bytes: ByteArray): ScreenCache {
    val r = BinaryReader(bytes)
    val header = ThreadHeader(r.str(), r.nullableStr(), ROW_STATUS[r.byte()])
    val pendingCount = r.varInt()
    val pending = if (pendingCount == 0) emptyList() else List(pendingCount) { readPendingCard(r) }
    val history = HISTORY_STATE[r.byte()]
    val modelLabel = r.nullableStr()
    return ScreenCache(header, pending, history, modelLabel)
  }

  private fun writePendingCard(w: BinaryWriter, card: PendingCard) {
    when (card) {
      is ApprovalCard -> {
        w.byte(1)
        w.str(card.requestId.value)
        w.str(card.kind)
        w.str(card.title)
        w.str(card.detail)
        w.nullableStr(card.reason)
        w.varInt(card.options.size)
        for (option in card.options) {
          w.byte(option.decision.ordinal)
          w.str(option.label)
          w.nullableStr(option.warning)
        }
        w.byte((if (card.supportsFeedback) 1 else 0) or (if (card.inFlight) 2 else 0) or (if (card.answerable) 4 else 0))
      }
      is QuestionCard -> {
        w.byte(2)
        w.str(card.requestId.value)
        w.varInt(card.questions.size)
        for (q in card.questions) {
          w.str(q.id)
          w.nullableStr(q.header)
          w.str(q.prompt)
          w.varInt(q.options.size)
          for (o in q.options) {
            w.str(o.label)
            w.nullableStr(o.description)
            w.nullableStr(o.value)
          }
          w.varInt(q.minSelections)
          w.nullableStr(q.initialAnswer)
          w.byte(
            (if (q.multiSelect) 1 else 0) or
              (if (q.required) 2 else 0) or
              (if (q.allowCustomAnswer) 4 else 0) or
              (if (q.optional) 8 else 0),
          )
        }
        w.byte((if (card.dismissible) 1 else 0) or (if (card.inFlight) 2 else 0) or (if (card.answerable) 4 else 0))
      }
    }
  }

  private fun readPendingCard(r: BinaryReader): PendingCard =
    when (r.byte()) {
      1 -> {
        val requestId = RuntimeRequestId(r.str())
        val kind = r.str()
        val title = r.str()
        val detail = r.str()
        val reason = r.nullableStr()
        val optCount = r.varInt()
        val options = if (optCount == 0) emptyList() else List(optCount) { ApprovalOption(APPROVAL_DECISION[r.byte()], r.str(), r.nullableStr()) }
        val flags = r.byte()
        ApprovalCard(requestId, kind, title, detail, reason, options, (flags and 1) != 0, (flags and 2) != 0, (flags and 4) != 0)
      }
      2 -> {
        val requestId = RuntimeRequestId(r.str())
        val qCount = r.varInt()
        val questions =
          if (qCount == 0) emptyList()
          else
            List(qCount) {
              val id = r.str()
              val header = r.nullableStr()
              val prompt = r.str()
              val oCount = r.varInt()
              val options = if (oCount == 0) emptyList() else List(oCount) { QuestionOption(r.str(), r.nullableStr(), r.nullableStr()) }
              val minSelections = r.varInt()
              val initialAnswer = r.nullableStr()
              val qFlags = r.byte()
              Question(id, header, prompt, options, (qFlags and 1) != 0, minSelections, (qFlags and 2) != 0, (qFlags and 4) != 0, initialAnswer, (qFlags and 8) != 0)
            }
        val flags = r.byte()
        QuestionCard(requestId, questions, (flags and 1) != 0, (flags and 2) != 0, (flags and 4) != 0)
      }
      else -> error("Unknown pending card tag")
    }

  private fun writeRow(w: BinaryWriter, row: FeedRow) {
    when (row) {
      is UserMessageRow -> {
        w.byte(1)
        writeCommon(w, row)
        w.str(row.messageId.value)
        w.str(row.text)
        w.varInt(row.attachments.size)
        for (chip in row.attachments) {
          w.str(chip.id)
          w.str(chip.name)
          w.str(chip.mimeType)
          w.bool(chip.isImage)
        }
        w.long64(row.sentAtEpochMs)
        w.byte(row.delivery.ordinal)
      }
      is AssistantMessageRow -> {
        w.byte(2)
        writeCommon(w, row)
        w.str(row.messageId.value)
        writeBlocks(w, row.blocks)
        w.bool(row.streaming)
      }
      is ReasoningRow -> {
        w.byte(3)
        writeCommon(w, row)
        w.str(row.itemId.value)
        w.str(row.text)
        w.bool(row.streaming)
        w.str(row.summary)
      }
      is RunFoldRow -> {
        w.byte(4)
        writeCommon(w, row)
        w.str(row.runId.value)
        w.byte(row.kind.ordinal)
        w.nullableLong64(row.startedAtEpochMs)
        w.nullableLong64(row.endedAtEpochMs)
        w.varInt(row.hiddenRowCount)
        w.varInt(row.agentCount)
      }
      is WorkGroupRow -> {
        w.byte(5)
        writeCommon(w, row)
        w.str(row.summary)
        w.byte((if (row.live) 1 else 0) or (if (row.failed) 2 else 0))
        w.varInt(row.entries.size)
        for (entry in row.entries) {
          w.str(entry.itemId.value)
          w.byte(entry.kind.ordinal)
          w.str(entry.label)
          w.nullableStr(entry.detail)
          w.byte((if (entry.live) 1 else 0) or (if (entry.failed) 2 else 0) or (if (entry.exitCode != null) 4 else 0))
          entry.exitCode?.let { w.zigZagInt(it) }
        }
      }
      is SubagentRow -> {
        w.byte(6)
        writeCommon(w, row)
        w.str(row.itemId.value)
        w.str(row.title)
        w.nullableStr(row.providerInstanceId)
        w.byte(row.status.ordinal)
        w.nullableLong64(row.startedAtEpochMs)
        w.nullableLong64(row.endedAtEpochMs)
      }
      is PlanRow -> {
        w.byte(7)
        writeCommon(w, row)
        w.str(row.itemId.value)
        writeBlocks(w, row.blocks)
        w.bool(row.streaming)
      }
      is ErrorRow -> {
        w.byte(8)
        writeCommon(w, row)
        w.str(row.itemId.value)
        w.str(row.failureClass)
        w.str(row.message)
        w.nullableLong64(row.atEpochMs)
      }
      is NoticeRow -> {
        w.byte(9)
        writeCommon(w, row)
        w.str(row.itemId.value)
        w.byte(row.level.ordinal)
        w.str(row.text)
      }
      is DividerRow -> {
        w.byte(10)
        writeCommon(w, row)
        w.byte(row.kind.ordinal)
        w.str(row.label)
        w.byte((if (row.active) 1 else 0) or (if (row.failed) 2 else 0))
      }
      is UnsupportedRow -> {
        w.byte(11)
        writeCommon(w, row)
        w.str(row.itemId.value)
        w.str(row.itemType)
        w.str(row.title)
      }
    }
  }

  private fun writeCommon(w: BinaryWriter, row: FeedRow) {
    w.str(row.key)
    w.nullableStr(row.foldKey)
    w.long64(row.revision)
  }

  private fun readRow(r: BinaryReader): FeedRow {
    val tag = r.byte()
    val key = r.str()
    val foldKey = r.nullableStr()
    val revision = r.long64()
    return when (tag) {
      1 -> {
        val messageId = MessageId(r.str())
        val text = r.str()
        val count = r.varInt()
        val attachments = if (count == 0) emptyList() else List(count) { AttachmentChip(r.str(), r.str(), r.str(), r.bool()) }
        UserMessageRow(key, foldKey, revision, messageId, text, attachments, r.long64(), DELIVERY[r.byte()])
      }
      2 -> AssistantMessageRow(key, foldKey, revision, MessageId(r.str()), readBlocks(r), r.bool())
      3 -> ReasoningRow(key, foldKey, revision, ItemId(r.str()), r.str(), r.bool(), r.str())
      4 -> RunFoldRow(key, foldKey, revision, RunId(r.str()), FOLD_KIND[r.byte()], r.nullableLong64(), r.nullableLong64(), r.varInt(), r.varInt())
      5 -> {
        val summary = r.str()
        val flags = r.byte()
        val count = r.varInt()
        val entries =
          if (count == 0) emptyList()
          else
            List(count) {
              val itemId = ItemId(r.str())
              val kind = WORK_KIND[r.byte()]
              val label = r.str()
              val detail = r.nullableStr()
              val eFlags = r.byte()
              val exitCode = if ((eFlags and 4) != 0) r.zigZagInt() else null
              WorkEntry(itemId, kind, label, detail, (eFlags and 1) != 0, (eFlags and 2) != 0, exitCode)
            }
        WorkGroupRow(key, foldKey, revision, summary, (flags and 1) != 0, (flags and 2) != 0, entries)
      }
      6 -> SubagentRow(key, foldKey, revision, ItemId(r.str()), r.str(), r.nullableStr(), SUBAGENT_STATUS[r.byte()], r.nullableLong64(), r.nullableLong64())
      7 -> PlanRow(key, foldKey, revision, ItemId(r.str()), readBlocks(r), r.bool())
      8 -> ErrorRow(key, foldKey, revision, ItemId(r.str()), r.str(), r.str(), r.nullableLong64())
      9 -> NoticeRow(key, foldKey, revision, ItemId(r.str()), NOTICE_LEVEL[r.byte()], r.str())
      10 -> {
        val kind = DIVIDER_KIND[r.byte()]
        val label = r.str()
        val flags = r.byte()
        DividerRow(key, foldKey, revision, kind, label, (flags and 1) != 0, (flags and 2) != 0)
      }
      11 -> UnsupportedRow(key, foldKey, revision, ItemId(r.str()), r.str(), r.str())
      else -> error("Unknown feed row tag $tag")
    }
  }

  private fun writeBlocks(w: BinaryWriter, blocks: List<MdBlock>) {
    w.varInt(blocks.size)
    for (index in blocks.indices) writeBlock(w, blocks[index])
  }

  private fun readBlocks(r: BinaryReader): List<MdBlock> {
    val count = r.varInt()
    if (count == 0) return emptyList()
    val out = ArrayList<MdBlock>(count)
    repeat(count) { out.add(readBlock(r)) }
    return out
  }

  private fun writeBlock(w: BinaryWriter, block: MdBlock) {
    when (block) {
      is MdParagraph -> {
        w.byte(1)
        writeInline(w, block.text)
      }
      is MdHeading -> {
        w.byte(2)
        w.byte(block.level)
        writeInline(w, block.text)
      }
      is MdCode -> {
        w.byte(3)
        w.nullableStr(block.language)
        w.str(block.code)
        val highlights = block.highlights
        w.varInt(highlights.size)
        var prevStart = 0
        for (index in highlights.indices) {
          val span = highlights[index]
          w.varInt(span.start - prevStart)
          w.varInt(span.end - span.start)
          w.byte(span.token.ordinal)
          prevStart = span.start
        }
      }
      is MdList -> {
        w.byte(4)
        w.bool(block.ordered)
        w.varInt(block.start)
        w.varInt(block.items.size)
        for (item in block.items) {
          w.byte(when (item.checked) {
            null -> 0
            false -> 1
            true -> 2
          })
          writeBlocks(w, item.blocks)
        }
      }
      is MdQuote -> {
        w.byte(5)
        writeBlocks(w, block.blocks)
      }
      is MdTable -> {
        w.byte(6)
        w.varInt(block.header.size)
        for (cell in block.header) writeInline(w, cell)
        w.varInt(block.rows.size)
        for (row in block.rows) {
          w.varInt(row.size)
          for (cell in row) writeInline(w, cell)
        }
      }
      MdRule -> w.byte(7)
      is MdImage -> {
        w.byte(8)
        w.str(block.url)
        w.str(block.alt)
      }
    }
  }

  private fun readBlock(r: BinaryReader): MdBlock =
    when (val tag = r.byte()) {
      1 -> MdParagraph(readInline(r))
      2 -> MdHeading(r.byte(), readInline(r))
      3 -> {
        val language = r.nullableStr()
        val code = r.str()
        val count = r.varInt()
        val highlights =
          if (count == 0) emptyList()
          else {
            val out = ArrayList<CodeSpan>(count)
            var prevStart = 0
            repeat(count) {
              val start = prevStart + r.varInt()
              val len = r.varInt()
              val token = CODE_TOKEN[r.byte()]
              out.add(CodeSpan(start, start + len, token))
              prevStart = start
            }
            out
          }
        MdCode(language, code, highlights)
      }
      4 -> {
        val ordered = r.bool()
        val start = r.varInt()
        val count = r.varInt()
        val items =
          if (count == 0) emptyList()
          else
            List(count) {
              val checked = when (r.byte()) {
                1 -> false
                2 -> true
                else -> null
              }
              MdListItem(checked, readBlocks(r))
            }
        MdList(ordered, start, items)
      }
      5 -> MdQuote(readBlocks(r))
      6 -> {
        val hCount = r.varInt()
        val header = if (hCount == 0) emptyList() else List(hCount) { readInline(r) }
        val rCount = r.varInt()
        val rows =
          if (rCount == 0) emptyList()
          else
            List(rCount) {
              val cCount = r.varInt()
              if (cCount == 0) emptyList() else List(cCount) { readInline(r) }
            }
        MdTable(header, rows)
      }
      7 -> MdRule
      8 -> MdImage(r.str(), r.str())
      else -> error("Unknown markdown block tag $tag")
    }

  private fun writeInline(w: BinaryWriter, inline: MdInline) {
    w.str(inline.text)
    val spans = inline.spans
    w.varInt(spans.size)
    for (index in spans.indices) {
      val span = spans[index]
      w.varInt(span.start)
      w.varInt(span.end - span.start)
      val hasUrl = span.url != null
      w.byte(span.style.ordinal or (if (hasUrl) 0x80 else 0))
      if (hasUrl) w.str(span.url!!)
    }
  }

  private fun readInline(r: BinaryReader): MdInline {
    val text = r.str()
    val count = r.varInt()
    if (count == 0) return MdInline(text, emptyList())
    val spans = ArrayList<InlineSpan>(count)
    repeat(count) {
      val start = r.varInt()
      val len = r.varInt()
      val tag = r.byte()
      val style = INLINE_STYLE[tag and 0x7F]
      val url = if ((tag and 0x80) != 0) r.str() else null
      spans.add(InlineSpan(start, start + len, style, url))
    }
    return MdInline(text, spans)
  }
}

internal class BinaryWriter(initialCapacity: Int = 512) {
  private var buf = ByteArray(initialCapacity)
  private var pos = 0

  fun reset() {
    pos = 0
  }

  fun toByteArray(): ByteArray = buf.copyOf(pos)

  private fun ensure(extra: Int) {
    val needed = pos + extra
    if (needed <= buf.size) return
    var next = buf.size * 2
    while (next < needed) next *= 2
    buf = buf.copyOf(next)
  }

  fun byte(value: Int) {
    ensure(1)
    buf[pos++] = value.toByte()
  }

  fun bool(value: Boolean) = byte(if (value) 1 else 0)

  fun varInt(value: Int) {
    var v = value
    ensure(5)
    while ((v and -0x80) != 0) {
      buf[pos++] = ((v and 0x7F) or 0x80).toByte()
      v = v ushr 7
    }
    buf[pos++] = v.toByte()
  }

  fun zigZagInt(value: Int) = varInt((value shl 1) xor (value shr 31))

  fun long64(value: Long) {
    ensure(8)
    val b = buf
    val p = pos
    b[p] = value.toByte()
    b[p + 1] = (value ushr 8).toByte()
    b[p + 2] = (value ushr 16).toByte()
    b[p + 3] = (value ushr 24).toByte()
    b[p + 4] = (value ushr 32).toByte()
    b[p + 5] = (value ushr 40).toByte()
    b[p + 6] = (value ushr 48).toByte()
    b[p + 7] = (value ushr 56).toByte()
    pos = p + 8
  }

  fun nullableLong64(value: Long?) {
    if (value == null) {
      byte(0)
    } else {
      byte(1)
      long64(value)
    }
  }

  fun nullableStr(value: String?) {
    if (value == null) {
      varInt(0)
    } else {
      writeUtf8WithOffset(value, 1)
    }
  }

  fun str(value: String) {
    writeUtf8WithOffset(value, 0)
  }

  private fun writeUtf8WithOffset(value: String, lenOffset: Int) {
    val len = value.length
    if (len == 0) {
      varInt(lenOffset)
      return
    }
    var ascii = true
    for (i in 0 until len) {
      if (value[i].code >= 0x80) {
        ascii = false
        break
      }
    }
    if (ascii) {
      varInt(len + lenOffset)
      ensure(len)
      val b = buf
      var p = pos
      for (i in 0 until len) b[p++] = value[i].code.toByte()
      pos = p
      return
    }
    val utf8 = value.encodeToByteArray()
    varInt(utf8.size + lenOffset)
    ensure(utf8.size)
    utf8.copyInto(buf, pos)
    pos += utf8.size
  }
}

internal class BinaryReader(private val buf: ByteArray) {
  private var pos = 0

  fun byte(): Int = buf[pos++].toInt() and 0xFF

  fun bool(): Boolean = buf[pos++] != 0.toByte()

  fun varInt(): Int {
    var result = 0
    var shift = 0
    while (true) {
      val b = buf[pos++].toInt()
      result = result or ((b and 0x7F) shl shift)
      if ((b and 0x80) == 0) return result
      shift += 7
    }
  }

  fun zigZagInt(): Int {
    val n = varInt()
    return (n ushr 1) xor -(n and 1)
  }

  fun long64(): Long {
    val b = buf
    val p = pos
    pos = p + 8
    return (b[p].toLong() and 0xFFL) or
      ((b[p + 1].toLong() and 0xFFL) shl 8) or
      ((b[p + 2].toLong() and 0xFFL) shl 16) or
      ((b[p + 3].toLong() and 0xFFL) shl 24) or
      ((b[p + 4].toLong() and 0xFFL) shl 32) or
      ((b[p + 5].toLong() and 0xFFL) shl 40) or
      ((b[p + 6].toLong() and 0xFFL) shl 48) or
      ((b[p + 7].toLong() and 0xFFL) shl 56)
  }

  fun nullableLong64(): Long? = if (bool()) long64() else null

  fun str(): String {
    val byteLen = varInt()
    if (byteLen == 0) return ""
    val start = pos
    pos = start + byteLen
    return buf.decodeToString(start, start + byteLen)
  }

  fun nullableStr(): String? {
    val encoded = varInt()
    if (encoded == 0) return null
    val byteLen = encoded - 1
    if (byteLen == 0) return ""
    val start = pos
    pos = start + byteLen
    return buf.decodeToString(start, start + byteLen)
  }
}
