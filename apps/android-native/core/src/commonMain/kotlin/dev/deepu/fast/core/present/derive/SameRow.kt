package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkGroupRow

internal object SameRow {
  fun same(a: FeedRow, b: FeedRow): Boolean {
    if (a === b) return true
    if (a is AssistantMessageRow && b is AssistantMessageRow) {
      return a.messageId == b.messageId && a.customKey == b.customKey && a.foldKey == b.foldKey && a.text === b.text && a.blocks === b.blocks && a.streaming == b.streaming
    }
    if (a is UserMessageRow && b is UserMessageRow) {
      return a.messageId == b.messageId && a.customKey == b.customKey && a.foldKey == b.foldKey && a.text == b.text &&
        a.attachments == b.attachments && a.sentAtEpochMs == b.sentAtEpochMs && a.delivery == b.delivery
    }
    if (a.key != b.key || a.foldKey != b.foldKey) return false
    return when (a) {
      is AssistantMessageRow -> false
      is PlanRow -> b is PlanRow && a.text === b.text && a.blocks === b.blocks && a.streaming == b.streaming && a.itemId == b.itemId
      is ReasoningRow ->
        b is ReasoningRow && a.text === b.text && a.preview == b.preview && a.streaming == b.streaming && a.summary == b.summary && a.itemId == b.itemId
      is UserMessageRow -> false
      is RunFoldRow ->
        b is RunFoldRow && a.runId == b.runId && a.kind == b.kind && a.startedAtEpochMs == b.startedAtEpochMs &&
          a.endedAtEpochMs == b.endedAtEpochMs && a.hiddenRowCount == b.hiddenRowCount && a.agentCount == b.agentCount && a.open == b.open
      is WorkGroupRow -> b is WorkGroupRow && a.summary == b.summary && a.live == b.live && a.failed == b.failed && a.entries == b.entries
      is SubagentRow ->
        b is SubagentRow && a.itemId == b.itemId && a.title == b.title && a.providerInstanceId == b.providerInstanceId && a.status == b.status &&
          a.startedAtEpochMs == b.startedAtEpochMs && a.endedAtEpochMs == b.endedAtEpochMs
      is ErrorRow ->
        b is ErrorRow && a.itemId == b.itemId && a.failureClass == b.failureClass && a.message == b.message && a.atEpochMs == b.atEpochMs
      is NoticeRow -> b is NoticeRow && a.itemId == b.itemId && a.level == b.level && a.text == b.text
      is DividerRow -> b is DividerRow && a.kind == b.kind && a.label == b.label && a.active == b.active && a.failed == b.failed
      is UnsupportedRow -> b is UnsupportedRow && a.itemId == b.itemId && a.itemType == b.itemType && a.title == b.title
    }
  }

  fun placed(row: FeedRow, foldKey: String?, hiddenCount: Int?): FeedRow {
    val hidden = if (row is RunFoldRow && row.kind != FoldKind.Working) hiddenCount ?: row.hiddenRowCount else null
    if (row.foldKey == foldKey && (row !is RunFoldRow || hidden == null || hidden == row.hiddenRowCount)) return row
    return when (row) {
      is AssistantMessageRow -> row.withFold(foldKey)
      is PlanRow -> PlanRow(row.key, foldKey, row.itemId, row.text, row.blocks, row.streaming)
      is ReasoningRow -> ReasoningRow(row.key, foldKey, row.itemId, row.text, row.preview, row.streaming, row.summary)
      is UserMessageRow -> row.withFold(foldKey)
      is RunFoldRow -> RunFoldRow(row.key, foldKey, row.runId, row.kind, row.startedAtEpochMs, row.endedAtEpochMs, hidden ?: row.hiddenRowCount, row.agentCount, row.open)
      is WorkGroupRow -> WorkGroupRow(row.key, foldKey, row.summary, row.live, row.failed, row.entries)
      is SubagentRow -> SubagentRow(row.key, foldKey, row.itemId, row.title, row.providerInstanceId, row.status, row.startedAtEpochMs, row.endedAtEpochMs)
      is ErrorRow -> ErrorRow(row.key, foldKey, row.itemId, row.failureClass, row.message, row.atEpochMs)
      is NoticeRow -> NoticeRow(row.key, foldKey, row.itemId, row.level, row.text)
      is DividerRow -> DividerRow(row.key, foldKey, row.kind, row.label, row.active, row.failed)
      is UnsupportedRow -> UnsupportedRow(row.key, foldKey, row.itemId, row.itemType, row.title)
    }
  }
}
