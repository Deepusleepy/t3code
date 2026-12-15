package dev.deepu.fast.core.model

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId

/**
 * One render-ready transcript row. `key` is stable across updates and is the list item key.
 * `foldKey` names the run fold that hides this row while collapsed; null means always visible.
 * `revision` changes whenever the row's rendered content changes, so UI caches key on (key, revision).
 */
sealed interface FeedRow {
  val key: String
  val foldKey: String?
  val revision: Long
}

data class UserMessageRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val messageId: MessageId,
  val text: String,
  val attachments: List<AttachmentChip>,
  val sentAtEpochMs: Long,
  val delivery: Delivery,
) : FeedRow

enum class Delivery { Sent, Pending, Queued, Failed }

data class AttachmentChip(val id: String, val name: String, val mimeType: String, val isImage: Boolean)

data class AssistantMessageRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val messageId: MessageId,
  val blocks: List<MdBlock>,
  val streaming: Boolean,
) : FeedRow

data class ReasoningRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val text: String,
  val streaming: Boolean,
  val summary: String = "",
) : FeedRow

data class RunFoldRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val runId: RunId,
  val kind: FoldKind,
  val startedAtEpochMs: Long?,
  val endedAtEpochMs: Long?,
  val hiddenRowCount: Int,
  val agentCount: Int,
) : FeedRow

enum class FoldKind { Working, Worked, Stopped, Continued, Pending }

data class WorkGroupRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val summary: String,
  val live: Boolean,
  val failed: Boolean,
  val entries: List<WorkEntry>,
) : FeedRow

data class WorkEntry(
  val itemId: ItemId,
  val kind: WorkKind,
  val label: String,
  val detail: String?,
  val live: Boolean,
  val failed: Boolean,
  val exitCode: Int?,
)

enum class WorkKind { Command, Edit, Read, Search, Web, Agent, Tool, Warning, Alert, Message, Reasoning }

data class SubagentRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val title: String,
  val providerInstanceId: String?,
  val status: SubagentStatus,
  val startedAtEpochMs: Long?,
  val endedAtEpochMs: Long?,
) : FeedRow

enum class SubagentStatus { Working, Done, Failed, Stopped }

data class PlanRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val blocks: List<MdBlock>,
  val streaming: Boolean,
) : FeedRow

data class ErrorRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val failureClass: String,
  val message: String,
  val atEpochMs: Long?,
) : FeedRow

data class NoticeRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val level: NoticeLevel,
  val text: String,
) : FeedRow

enum class NoticeLevel { Info, Warning, Error }

data class DividerRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val kind: DividerKind,
  val label: String,
  val active: Boolean,
  val failed: Boolean,
) : FeedRow

enum class DividerKind { NewSession, Compaction, ModelSwitch, Handoff, Fork, Other }

/** An item the native client cannot draw yet. The UI shows a generic row that opens the web view. */
data class UnsupportedRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val itemType: String,
  val title: String,
) : FeedRow

/** Markdown parsed at ingest. Inline styling is precomputed as spans over plain text. */
sealed interface MdBlock

data class MdParagraph(val text: MdInline) : MdBlock

data class MdHeading(val level: Int, val text: MdInline) : MdBlock

data class MdCode(val language: String?, val code: String, val highlights: List<CodeSpan>) : MdBlock

data class MdList(val ordered: Boolean, val start: Int, val items: List<MdListItem>) : MdBlock

data class MdListItem(val checked: Boolean?, val blocks: List<MdBlock>)

data class MdQuote(val blocks: List<MdBlock>) : MdBlock

data class MdTable(val header: List<MdInline>, val rows: List<List<MdInline>>) : MdBlock

data object MdRule : MdBlock

data class MdImage(val url: String, val alt: String) : MdBlock

data class MdInline(val text: String, val spans: List<InlineSpan>)

data class InlineSpan(val start: Int, val end: Int, val style: InlineStyle, val url: String? = null)

enum class InlineStyle { Bold, Italic, Code, Strike, Link }

data class CodeSpan(val start: Int, val end: Int, val token: CodeToken)

enum class CodeToken { Keyword, String, Number, Comment, Type, Function, Punctuation, Constant }
