package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.markdown.MarkdownDocument
import dev.deepu.fast.core.markdown.MarkdownParser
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

/**
 * Builds rows for one thread. Draft rows carry revision 0; [finalize] gives each a content revision
 * and returns the previous instance when nothing visible changed.
 */
internal class RowFactory {
  val previous = HashMap<String, FeedRow>()
  private val markdown = HashMap<String, MarkdownDocument>()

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

  fun withHiddenCount(row: RunFoldRow, count: Int) = row.copy(hiddenRowCount = count)

  fun withFoldKey(row: FeedRow, foldKey: String): FeedRow =
    when (row) {
      is UserMessageRow -> row.copy(foldKey = foldKey)
      is AssistantMessageRow -> row.copy(foldKey = foldKey)
      is ReasoningRow -> row.copy(foldKey = foldKey)
      is RunFoldRow -> row.copy(foldKey = foldKey)
      is WorkGroupRow -> row.copy(foldKey = foldKey)
      is SubagentRow -> row.copy(foldKey = foldKey)
      is PlanRow -> row.copy(foldKey = foldKey)
      is ErrorRow -> row.copy(foldKey = foldKey)
      is NoticeRow -> row.copy(foldKey = foldKey)
      is DividerRow -> row.copy(foldKey = foldKey)
      is UnsupportedRow -> row.copy(foldKey = foldKey)
    }

  fun finalize(draft: FeedRow): FeedRow {
    val revision = revisionOf(draft)
    val prior = previous[draft.key]
    if (prior != null && prior.revision == revision && withRevision(prior, 0) == draft) return prior
    return withRevision(draft, revision)
  }

  private fun revisionOf(draft: FeedRow): Long {
    val shape =
      when (draft) {
        is UserMessageRow -> draft.text.length
        is AssistantMessageRow -> draft.blocks.size * 1_000_003 + (if (draft.streaming) 1 else 0)
        is ReasoningRow -> draft.text.length * 3 + (if (draft.streaming) 1 else 0)
        is WorkGroupRow -> draft.entries.size * 7 + draft.summary.length
        is PlanRow -> draft.blocks.size
        else -> 0
      }
    val revision = (shape.toLong() shl 32) or (draft.hashCode().toLong() and 0xFFFF_FFFFL)
    return if (revision == 0L) 1L else revision
  }

  private fun withRevision(row: FeedRow, revision: Long): FeedRow =
    when (row) {
      is UserMessageRow -> row.copy(revision = revision)
      is AssistantMessageRow -> row.copy(revision = revision)
      is ReasoningRow -> row.copy(revision = revision)
      is RunFoldRow -> row.copy(revision = revision)
      is WorkGroupRow -> row.copy(revision = revision)
      is SubagentRow -> row.copy(revision = revision)
      is PlanRow -> row.copy(revision = revision)
      is ErrorRow -> row.copy(revision = revision)
      is NoticeRow -> row.copy(revision = revision)
      is DividerRow -> row.copy(revision = revision)
      is UnsupportedRow -> row.copy(revision = revision)
    }
}
