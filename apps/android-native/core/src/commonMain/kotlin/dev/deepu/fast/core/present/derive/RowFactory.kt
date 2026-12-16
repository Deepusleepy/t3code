package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.DividerKind
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow

internal class RowFactory {
  private var segmentPrior: List<FeedRow>? = null
  private var segmentMap: HashMap<String, FeedRow>? = null
  private var fallbackPrior: (() -> Map<String, FeedRow>)? = null
  private var fallbackMap: Map<String, FeedRow>? = null

  fun begin(segmentRows: List<FeedRow>?, fallback: (() -> Map<String, FeedRow>)?) {
    segmentPrior = segmentRows
    segmentMap = null
    fallbackPrior = fallback
    fallbackMap = null
  }

  fun end() {
    segmentPrior = null
    segmentMap = null
    fallbackPrior = null
    fallbackMap = null
  }

  fun user(id: MessageId, text: String, attachments: List<AttachmentChip>, sentAt: Long, delivery: Delivery) =
    UserMessageRow(null, id, text, attachments, sentAt, delivery)

  fun assistant(id: MessageId, text: TextChunks, streaming: Boolean) =
    AssistantMessageRow(null, id, text, null, streaming)

  fun reasoning(key: String, itemId: ItemId, text: TextChunks, streaming: Boolean, summary: FeedLabel): ReasoningRow {
    val prior = findByKey(key) as? ReasoningRow
    val preview = if (prior != null && prior.text === text) prior.preview else preview(text)
    return ReasoningRow(key, null, itemId, text, preview, streaming, summary)
  }

  fun runFold(key: String, runId: RunId, kind: FoldKind, start: Long?, end: Long?, hidden: Int, agents: Int) =
    RunFoldRow(key, null, runId, kind, start, end, hidden, agents, open = kind == FoldKind.Working || kind == FoldKind.Pending)

  fun work(key: String, summary: FeedLabel, live: Boolean, failed: Boolean, entries: List<WorkEntry>) =
    WorkGroupRow(key, null, summary, live, failed, entries)

  fun subagent(key: String, itemId: ItemId, title: FeedLabel, provider: String?, status: SubagentStatus, start: Long?, end: Long?) =
    SubagentRow(key, null, itemId, title, provider, status, start, end)

  fun plan(key: String, itemId: ItemId, markdown: TextChunks, streaming: Boolean) = PlanRow(key, null, itemId, markdown, null, streaming)

  fun error(key: String, itemId: ItemId, failureClass: String, message: String, at: Long?) = ErrorRow(key, null, itemId, failureClass, message, at)

  fun notice(key: String, itemId: ItemId, level: NoticeLevel, text: String) = NoticeRow(key, null, itemId, level, text)

  fun divider(key: String, kind: DividerKind, label: FeedLabel, active: Boolean, failed: Boolean) = DividerRow(key, null, kind, label, active, failed)

  fun unsupported(key: String, itemId: ItemId, type: String, title: FeedLabel) = UnsupportedRow(key, null, itemId, type, title)

  fun finalize(draft: FeedRow, foldKey: String? = draft.foldKey, hiddenCount: Int? = null): FeedRow {
    val placed = SameRow.placed(draft, foldKey, hiddenCount)
    val prior = findFor(draft) ?: return placed
    return if (SameRow.same(prior, placed)) prior else placed
  }

  private fun findFor(draft: FeedRow): FeedRow? {
    val seg = segmentPrior
    if (seg != null) {
      if (seg.size <= LINEAR_SCAN_LIMIT) {
        for (i in seg.indices) {
          val row = seg[i]
          if (sameIdentity(row, draft)) return row
        }
        return null
      }
      val map = segmentMap ?: HashMap<String, FeedRow>(seg.size * 2).also { m -> for (r in seg) m[r.key] = r; segmentMap = m }
      return map[draft.key]
    }
    val fb = fallbackPrior ?: return null
    val map = fallbackMap ?: fb().also { fallbackMap = it }
    return map[draft.key]
  }

  private fun findByKey(key: String): FeedRow? {
    val seg = segmentPrior
    if (seg != null) {
      if (seg.size <= LINEAR_SCAN_LIMIT) {
        for (i in seg.indices) {
          val row = seg[i]
          if (row.key == key) return row
        }
        return null
      }
      val map = segmentMap ?: HashMap<String, FeedRow>(seg.size * 2).also { m -> for (r in seg) m[r.key] = r; segmentMap = m }
      return map[key]
    }
    val fb = fallbackPrior ?: return null
    val map = fallbackMap ?: fb().also { fallbackMap = it }
    return map[key]
  }

  private fun sameIdentity(a: FeedRow, b: FeedRow): Boolean =
    when (b) {
      is UserMessageRow -> a is UserMessageRow && a.messageId == b.messageId && a.customKey == b.customKey
      is AssistantMessageRow -> a is AssistantMessageRow && a.messageId == b.messageId && a.customKey == b.customKey
      else -> a.key == b.key
    }

  companion object {
    private const val LINEAR_SCAN_LIMIT = 16

    fun preview(text: TextChunks): String {
      if (text.length <= ReasoningRow.PREVIEW_CHARS) return text.toString()
      val head = text.slice(0, ReasoningRow.PREVIEW_CHARS)
      val cut = maxOf(head.lastIndexOf('\n'), head.lastIndexOf(' '))
      return if (cut > 0) head.substring(0, cut) else head
    }
  }
}
