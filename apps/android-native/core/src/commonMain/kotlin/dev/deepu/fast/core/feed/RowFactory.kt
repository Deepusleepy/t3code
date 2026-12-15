package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.markdown.MarkdownDocument
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.markdown.StableHasher
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow

internal class RowFactory {
  val previous = HashMap<String, FeedRow>()
  private val markdown = HashMap<String, MarkdownDocument>()
  private val hasher = StableHasher()

  fun blocks(key: String, text: String): List<MdBlock> {
    val document = MarkdownParser.parse(text, markdown[key])
    markdown[key] = document
    return document.blocks
  }

  fun pruneMarkdown(liveKeys: Set<String>) {
    if (markdown.size > liveKeys.size * 2 + 64) markdown.keys.retainAll(liveKeys)
  }

  fun user(key: String, id: MessageId, text: String, attachments: List<AttachmentChip>, sentAt: Long, delivery: Delivery) =
    UserMessageRow(key, null, 0, id, text, attachments, sentAt, delivery)

  fun assistant(key: String, id: MessageId, text: String, streaming: Boolean) =
    AssistantMessageRow(key, null, 0, id, blocks(key, text), streaming)

  fun reasoning(key: String, itemId: ItemId, text: String, streaming: Boolean, summary: String) =
    ReasoningRow(key, null, 0, itemId, text, streaming, summary)

  fun runFold(key: String, runId: RunId, kind: FoldKind, start: Long?, end: Long?, hidden: Int, agents: Int) =
    RunFoldRow(key, null, 0, runId, kind, start, end, hidden, agents)

  fun work(key: String, summary: String, live: Boolean, failed: Boolean, entries: List<WorkEntry>) =
    WorkGroupRow(key, null, 0, summary, live, failed, entries)

  fun subagent(
    key: String,
    itemId: ItemId,
    title: String,
    provider: String?,
    status: SubagentStatus,
    start: Long?,
    end: Long?,
  ) = SubagentRow(key, null, 0, itemId, title, provider, status, start, end)

  fun plan(key: String, itemId: ItemId, markdownText: String, streaming: Boolean) =
    PlanRow(key, null, 0, itemId, blocks(key, markdownText), streaming)

  fun error(key: String, itemId: ItemId, failureClass: String, message: String, at: Long?) =
    ErrorRow(key, null, 0, itemId, failureClass, message, at)

  fun notice(key: String, itemId: ItemId, level: NoticeLevel, text: String) = NoticeRow(key, null, 0, itemId, level, text)

  fun divider(key: String, kind: DividerKind, label: String, active: Boolean, failed: Boolean) =
    DividerRow(key, null, 0, kind, label, active, failed)

  fun unsupported(key: String, itemId: ItemId, type: String, title: String) = UnsupportedRow(key, null, 0, itemId, type, title)

  fun finalize(draft: FeedRow, foldKey: String? = draft.foldKey, hiddenCount: Int = -1): FeedRow {
    val prior = if (previous.isEmpty()) null else previous[draft.key]
    if (prior != null && sameContent(draft, prior, foldKey, hiddenCount)) return prior
    val hashes =
      when (draft) {
        is AssistantMessageRow -> markdown[draft.key]?.takeIf { it.blocks === draft.blocks }?.blockHashes
        is PlanRow -> markdown[draft.key]?.takeIf { it.blocks === draft.blocks }?.blockHashes
        else -> null
      }
    val revision = RowHash.of(draft, hashes, hasher, foldKey, hiddenCount)
    return stamp(draft, foldKey, revision, hiddenCount)
  }

  private fun sameContent(draft: FeedRow, prior: FeedRow, foldKey: String?, hiddenCount: Int): Boolean {
    if (prior.foldKey != foldKey || prior.key != draft.key) return false
    return when (draft) {
      is UserMessageRow ->
        prior is UserMessageRow &&
          draft.messageId == prior.messageId &&
          draft.text == prior.text &&
          draft.sentAtEpochMs == prior.sentAtEpochMs &&
          draft.delivery == prior.delivery &&
          draft.attachments == prior.attachments
      is AssistantMessageRow ->
        prior is AssistantMessageRow &&
          draft.messageId == prior.messageId &&
          draft.streaming == prior.streaming &&
          sameBlocks(draft.blocks, prior.blocks)
      is ReasoningRow ->
        prior is ReasoningRow &&
          draft.itemId == prior.itemId &&
          draft.streaming == prior.streaming &&
          draft.summary == prior.summary &&
          draft.text == prior.text
      is RunFoldRow ->
        prior is RunFoldRow &&
          draft.runId == prior.runId &&
          draft.kind == prior.kind &&
          draft.startedAtEpochMs == prior.startedAtEpochMs &&
          draft.endedAtEpochMs == prior.endedAtEpochMs &&
          (if (hiddenCount >= 0) hiddenCount else draft.hiddenRowCount) == prior.hiddenRowCount &&
          draft.agentCount == prior.agentCount
      is WorkGroupRow ->
        prior is WorkGroupRow &&
          draft.summary == prior.summary &&
          draft.live == prior.live &&
          draft.failed == prior.failed &&
          draft.entries == prior.entries
      is SubagentRow ->
        prior is SubagentRow &&
          draft.itemId == prior.itemId &&
          draft.title == prior.title &&
          draft.providerInstanceId == prior.providerInstanceId &&
          draft.status == prior.status &&
          draft.startedAtEpochMs == prior.startedAtEpochMs &&
          draft.endedAtEpochMs == prior.endedAtEpochMs
      is PlanRow ->
        prior is PlanRow &&
          draft.itemId == prior.itemId &&
          draft.streaming == prior.streaming &&
          sameBlocks(draft.blocks, prior.blocks)
      is ErrorRow ->
        prior is ErrorRow &&
          draft.itemId == prior.itemId &&
          draft.failureClass == prior.failureClass &&
          draft.message == prior.message &&
          draft.atEpochMs == prior.atEpochMs
      is NoticeRow ->
        prior is NoticeRow &&
          draft.itemId == prior.itemId &&
          draft.level == prior.level &&
          draft.text == prior.text
      is DividerRow ->
        prior is DividerRow &&
          draft.kind == prior.kind &&
          draft.label == prior.label &&
          draft.active == prior.active &&
          draft.failed == prior.failed
      is UnsupportedRow ->
        prior is UnsupportedRow &&
          draft.itemId == prior.itemId &&
          draft.itemType == prior.itemType &&
          draft.title == prior.title
    }
  }

  private fun sameBlocks(a: List<MdBlock>, b: List<MdBlock>): Boolean {
    if (a === b) return true
    if (a.size != b.size) return false
    for (i in a.size - 1 downTo 0) {
      if (a[i] !== b[i] && a[i] != b[i]) return false
    }
    return true
  }

  private fun stamp(row: FeedRow, foldKey: String?, revision: Long, hiddenCount: Int): FeedRow =
    when (row) {
      is UserMessageRow -> row.copy(foldKey = foldKey, revision = revision)
      is AssistantMessageRow -> row.copy(foldKey = foldKey, revision = revision)
      is ReasoningRow -> row.copy(foldKey = foldKey, revision = revision)
      is RunFoldRow ->
        row.copy(foldKey = foldKey, revision = revision, hiddenRowCount = if (hiddenCount >= 0) hiddenCount else row.hiddenRowCount)
      is WorkGroupRow -> row.copy(foldKey = foldKey, revision = revision)
      is SubagentRow -> row.copy(foldKey = foldKey, revision = revision)
      is PlanRow -> row.copy(foldKey = foldKey, revision = revision)
      is ErrorRow -> row.copy(foldKey = foldKey, revision = revision)
      is NoticeRow -> row.copy(foldKey = foldKey, revision = revision)
      is DividerRow -> row.copy(foldKey = foldKey, revision = revision)
      is UnsupportedRow -> row.copy(foldKey = foldKey, revision = revision)
    }
}
