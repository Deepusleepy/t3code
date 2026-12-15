package dev.deepu.fast.core.model

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import kotlinx.serialization.Serializable

/**
 * One render-ready transcript row. `key` is stable across updates and is the list item key.
 * `foldKey` names the run fold that hides this row while collapsed; null means always visible.
 * `revision` changes whenever the row's rendered content changes, so UI caches key on (key, revision).
 */
@Serializable
sealed interface FeedRow {
  val key: String
  val foldKey: String?
  val revision: Long
}

@Serializable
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

@Serializable
enum class Delivery { Sent, Pending, Queued, Failed }

@Serializable
data class AttachmentChip(val id: String, val name: String, val mimeType: String, val isImage: Boolean)

@Serializable
data class AssistantMessageRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val messageId: MessageId,
  val blocks: List<MdBlock>,
  val streaming: Boolean,
) : FeedRow

@Serializable
data class ReasoningRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val text: String,
  val streaming: Boolean,
  val summary: String = "",
) : FeedRow

@Serializable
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
  val deferredCursor: String? = null,
  val deferredAnchorId: String? = null,
  val deferredItemCount: Int = 0,
) : FeedRow

@Serializable
enum class FoldKind { Working, Worked, Stopped, Continued, Pending }

@Serializable
data class WorkGroupRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val summary: String,
  val live: Boolean,
  val failed: Boolean,
  val entries: List<WorkEntry>,
) : FeedRow

@Serializable
data class WorkEntry(
  val itemId: ItemId,
  val kind: WorkKind,
  val label: String,
  val detail: String?,
  val live: Boolean,
  val failed: Boolean,
  val exitCode: Int?,
)

@Serializable
enum class WorkKind { Command, Edit, Read, Search, Web, Agent, Tool, Warning, Alert, Message, Reasoning }

@Serializable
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

@Serializable
enum class SubagentStatus { Working, Done, Failed, Stopped }

@Serializable
data class PlanRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val blocks: List<MdBlock>,
  val streaming: Boolean,
) : FeedRow

@Serializable
data class ErrorRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val failureClass: String,
  val message: String,
  val atEpochMs: Long?,
) : FeedRow

@Serializable
data class NoticeRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val level: NoticeLevel,
  val text: String,
) : FeedRow

@Serializable
enum class NoticeLevel { Info, Warning, Error }

@Serializable
data class DividerRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val kind: DividerKind,
  val label: String,
  val active: Boolean,
  val failed: Boolean,
) : FeedRow

@Serializable
enum class DividerKind { NewSession, Compaction, ModelSwitch, Handoff, Fork, Other }

/** An item the native client cannot draw yet. The UI shows a generic row that opens the web view. */
@Serializable
data class UnsupportedRow(
  override val key: String,
  override val foldKey: String?,
  override val revision: Long,
  val itemId: ItemId,
  val itemType: String,
  val title: String,
) : FeedRow

/** Markdown parsed at ingest. Inline styling is precomputed as spans over plain text. */
@Serializable
sealed interface MdBlock

@Serializable
data class MdParagraph(val text: MdInline) : MdBlock

@Serializable
data class MdHeading(val level: Int, val text: MdInline) : MdBlock

@Serializable
data class MdCode(val language: String?, val code: String, val highlights: List<CodeSpan>) : MdBlock

@Serializable
data class MdList(val ordered: Boolean, val start: Int, val items: List<MdListItem>) : MdBlock

@Serializable
data class MdListItem(val checked: Boolean?, val blocks: List<MdBlock>)

@Serializable
data class MdQuote(val blocks: List<MdBlock>) : MdBlock

@Serializable
data class MdTable(val header: List<MdInline>, val rows: List<List<MdInline>>) : MdBlock

@Serializable
data object MdRule : MdBlock

@Serializable
data class MdImage(val url: String, val alt: String) : MdBlock

@Serializable
data class MdInline(val text: String, val spans: List<InlineSpan>)

@Serializable
data class InlineSpan(val start: Int, val end: Int, val style: InlineStyle, val url: String? = null)

@Serializable
enum class InlineStyle { Bold, Italic, Code, Strike, Link }

@Serializable
data class CodeSpan(val start: Int, val end: Int, val token: CodeToken)

@Serializable
enum class CodeToken { Keyword, String, Number, Comment, Type, Function, Punctuation, Constant }
