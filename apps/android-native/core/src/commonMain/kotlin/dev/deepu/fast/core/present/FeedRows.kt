package dev.deepu.fast.core.present

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.outbox.SendMode

/**
 * One render-ready transcript row. [key] is stable across updates and is the list item key. Keys are unique within one
 * model whatever ids the host sends, and never start with `block:` or `history:`, which the list keeps for its own items.
 * [foldKey] names the run fold that hides this row while collapsed; null means always visible.
 * Rows compare by identity: a row that did not change is the same instance in the next model.
 */
sealed interface FeedRow {
  val key: String
  val foldKey: String?
}

/** [blocks] null means the row renders [text] plain. */
class AssistantMessageRow private constructor(
  private val keyOrFold: Any?,
  val messageId: MessageId,
  val text: TextChunks,
  val blocks: List<MdBlock>?,
  val streaming: Boolean,
) : FeedRow {
  private class Custom(val key: String?, val foldKey: String?)

  constructor(
    key: String,
    foldKey: String?,
    messageId: MessageId,
    text: TextChunks,
    blocks: List<MdBlock>?,
    streaming: Boolean,
  ) : this(
    keyOrFold = pack(if (key == messageId.value) null else key, foldKey),
    messageId = messageId,
    text = text,
    blocks = blocks,
    streaming = streaming,
  )

  internal constructor(
    foldKey: String?,
    messageId: MessageId,
    text: TextChunks,
    blocks: List<MdBlock>?,
    streaming: Boolean,
  ) : this(
    keyOrFold = pack(defaultCustomKey(PREFIX, messageId.value), foldKey),
    messageId = messageId,
    text = text,
    blocks = blocks,
    streaming = streaming,
  )

  override val key: String
    get() = customKey ?: messageId.value

  override val foldKey: String?
    get() =
      when (val held = keyOrFold) {
        is String -> held
        is Custom -> held.foldKey
        else -> null
      }

  internal val customKey: String?
    get() = (keyOrFold as? Custom)?.key

  internal val hasDefaultKey: Boolean
    get() = customKey == null

  private class Planned(val pieces: List<ReplyPiece>?)

  private var planned: Planned? = null

  /** How the finished reply splits into list items; null when it draws as one. Worked out once per row. */
  val pieces: List<ReplyPiece>?
    get() =
      (planned ?: Planned(if (streaming) null else ReplyPieces.of(text, blocks)).also { planned = it }).pieces

  internal fun withBlocks(blocks: List<MdBlock>?): AssistantMessageRow =
    if (this.blocks === blocks) this else AssistantMessageRow(keyOrFold, messageId, text, blocks, streaming)

  internal fun withPatched(text: TextChunks, blocks: List<MdBlock>?): AssistantMessageRow =
    AssistantMessageRow(keyOrFold, messageId, text, blocks, streaming)

  internal fun withFold(foldKey: String?): AssistantMessageRow =
    if (this.foldKey == foldKey) this else AssistantMessageRow(pack(customKey, foldKey), messageId, text, blocks, streaming)

  internal fun withKey(key: String): AssistantMessageRow = AssistantMessageRow(key, foldKey, messageId, text, blocks, streaming)

  internal companion object {
    const val PREFIX = "assistant:"

    fun keyFor(id: String): String = defaultCustomKey(PREFIX, id) ?: id

    private fun pack(customKey: String?, foldKey: String?): Any? =
      if (customKey == null) foldKey else Custom(customKey, foldKey)
  }
}

/** Who wrote a user message when it was not this user. */
sealed interface MessageAuthor {
  data class Guest(val name: String) : MessageAuthor

  data object Automation : MessageAuthor

  data object T3Code : MessageAuthor

  /** Another agent, in [thread] on this host or, when [environment] is set, on that linked host, which calls it [title]. */
  data class Agent(val thread: ThreadId?, val environment: EnvironmentId?, val title: String?) : MessageAuthor
}

class UserMessageRow private constructor(
  val sentAtEpochMs: Long,
  val messageId: MessageId,
  val text: String,
  private val extra: Any?,
) : FeedRow {
  private class Extra(val customKey: String?, val foldKey: String?, val attachments: List<AttachmentChip>, val delivery: Delivery, val author: MessageAuthor?)

  constructor(
    key: String,
    foldKey: String?,
    messageId: MessageId,
    text: String,
    attachments: List<AttachmentChip>,
    sentAtEpochMs: Long,
    delivery: Delivery,
    author: MessageAuthor? = null,
  ) : this(
    sentAtEpochMs = sentAtEpochMs,
    messageId = messageId,
    text = text,
    extra = pack(if (key == messageId.value) null else key, foldKey, attachments, delivery, author),
  )

  internal constructor(
    foldKey: String?,
    messageId: MessageId,
    text: String,
    attachments: List<AttachmentChip>,
    sentAtEpochMs: Long,
    delivery: Delivery,
    author: MessageAuthor? = null,
  ) : this(sentAtEpochMs = sentAtEpochMs, messageId = messageId, text = text, extra = pack(defaultCustomKey(PREFIX, messageId.value), foldKey, attachments, delivery, author))

  override val key: String
    get() = customKey ?: messageId.value

  override val foldKey: String?
    get() =
      when (val held = extra) {
        is String -> held
        is Extra -> held.foldKey
        else -> null
      }

  val attachments: List<AttachmentChip>
    get() = (extra as? Extra)?.attachments ?: emptyList()

  val delivery: Delivery
    get() =
      when (val held = extra) {
        is Delivery -> held
        is Extra -> held.delivery
        else -> Delivery.Sent
      }

  val author: MessageAuthor?
    get() = (extra as? Extra)?.author

  internal val customKey: String?
    get() = (extra as? Extra)?.customKey

  internal val hasDefaultKey: Boolean
    get() = customKey == null

  internal fun withFold(foldKey: String?): UserMessageRow =
    if (this.foldKey == foldKey) this else UserMessageRow(sentAtEpochMs, messageId, text, pack(customKey, foldKey, attachments, delivery, author))

  internal fun withKey(key: String): UserMessageRow = UserMessageRow(key, foldKey, messageId, text, attachments, sentAtEpochMs, delivery, author)

  internal companion object {
    const val PREFIX = "user:"

    private fun pack(customKey: String?, foldKey: String?, attachments: List<AttachmentChip>, delivery: Delivery, author: MessageAuthor?): Any? =
      when {
        author != null -> Extra(customKey, foldKey, attachments, delivery, author)
        customKey == null && attachments.isEmpty() && delivery === Delivery.Sent -> foldKey
        customKey == null && foldKey == null && attachments.isEmpty() -> delivery
        else -> Extra(customKey, foldKey, attachments, delivery, null)
      }
  }
}

private fun defaultCustomKey(prefix: String, id: String): String? = if (id.indexOf(':') < 0) null else "$prefix$id"

internal fun FeedRow.fallbackKey(attempt: Int): String =
  when {
    attempt == 1 && this is UserMessageRow && hasDefaultKey -> UserMessageRow.PREFIX + key
    attempt == 1 && this is AssistantMessageRow && hasDefaultKey -> AssistantMessageRow.PREFIX + key
    else -> "dup:$attempt:$key"
  }

internal fun FeedRow.withKey(key: String): FeedRow =
  when (this) {
    is AssistantMessageRow -> withKey(key)
    is UserMessageRow -> withKey(key)
    is ReasoningRow -> ReasoningRow(key, foldKey, itemId, text, preview, streaming, summary, evidence)
    is RunFoldRow -> RunFoldRow(key, foldKey, runId, kind, startedAtEpochMs, endedAtEpochMs, hiddenRowCount, agentCount, open)
    is WorkGroupRow -> WorkGroupRow(key, foldKey, summary, live, failed, entries)
    is SubagentRow -> SubagentRow(key, foldKey, itemId, title, providerInstanceId, status, startedAtEpochMs, endedAtEpochMs, childThreadId)
    is PlanRow -> PlanRow(key, foldKey, itemId, text, blocks, streaming)
    is ErrorRow -> ErrorRow(key, foldKey, itemId, failureClass, message, atEpochMs)
    is NoticeRow -> NoticeRow(key, foldKey, itemId, level, text, mcpSignIn, peerRequest)
    is DividerRow -> DividerRow(key, foldKey, kind, label, active, failed)
    is UnsupportedRow -> UnsupportedRow(key, foldKey, itemId, itemType, title)
  }

/** How a message stands: shown by the host as sent or failed, or still on this device. */
sealed interface Delivery {
  data object Sent : Delivery

  data class UnreadSteer(val continuesLabel: Boolean) : Delivery

  data object Failed : Delivery

  /** What the stored command will do, and to which reply. */
  @ConsistentCopyVisibility
  data class Pending internal constructor(val operation: OperationModel, val mode: SendMode, val targetLabel: String?) : Delivery
}

/** [sentAs] is the place this file had in its message as sent, while the message surely still holds the same files in the same places. */
data class AttachmentChip(val id: String, val name: String, val mimeType: String, val isImage: Boolean, val sizeBytes: Long, val sentAs: Int? = null)

/** [preview] is what a collapsed row shows: the first [PREVIEW_CHARS] of the text, cut back to a break. */
class ReasoningRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val text: TextChunks,
  val preview: String,
  val streaming: Boolean,
  val summary: FeedLabel,
  val evidence: EvidenceRef? = null,
) : FeedRow {
  companion object {
    const val PREVIEW_CHARS = 600
  }
}

/** [open] says whether the run's rows show. A fold opens by default while its run works or waits, and the screen's toggle flips that. */
class RunFoldRow(
  override val key: String,
  override val foldKey: String?,
  val runId: RunId,
  val kind: FoldKind,
  val startedAtEpochMs: Long?,
  val endedAtEpochMs: Long?,
  val hiddenRowCount: Int,
  val agentCount: Int,
  val open: Boolean,
) : FeedRow

enum class FoldKind { Working, Worked, Stopped, Continued, Pending }

class WorkGroupRow(
  override val key: String,
  override val foldKey: String?,
  val summary: FeedLabel,
  val live: Boolean,
  val failed: Boolean,
  val entries: List<WorkEntry>,
) : FeedRow

data class WorkEntry(
  val itemId: ItemId,
  val kind: WorkKind,
  val label: FeedLabel,
  val detail: String?,
  val live: Boolean,
  val failed: Boolean,
  val exitCode: Int?,
  /** What the entry can show when opened; null when its label says everything. */
  val evidence: EvidenceRef? = null,
)

/**
 * The body behind a work entry. [revision] changes whenever the body may have changed. [fetches]: the
 * phone lacks the body and asks the host on open. [running]: the item is still producing output.
 * [source]: the thread the item was made in, which a fork's inherited rows do not share with their thread.
 */
data class EvidenceRef(
  val kind: EvidenceKind,
  internal val updatedAtMs: Long,
  val fetches: Boolean,
  val running: Boolean,
  internal val local: RawJson? = null,
  internal val source: ThreadId? = null,
  val outputExpired: Boolean = false,
) {
  val revision: String
    get() = if (running) LIVE else if (updatedAtMs < 0) SETTLED else isoInstant(updatedAtMs)

  internal companion object {
    const val LIVE = "live"
    const val SETTLED = "settled"
  }
}

enum class EvidenceKind { Command, FileChange, FileSearch, WebSearch, Tool, Reasoning }

enum class WorkKind { Command, Edit, Read, Search, Web, Agent, Tool, Warning, Alert, Message, Reasoning }

class SubagentRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val title: FeedLabel,
  val providerInstanceId: String?,
  val status: SubagentStatus,
  val startedAtEpochMs: Long?,
  val endedAtEpochMs: Long?,
  val childThreadId: ThreadId?,
) : FeedRow

enum class SubagentStatus { Working, Done, Failed, Stopped }

class PlanRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val text: TextChunks,
  val blocks: List<MdBlock>?,
  val streaming: Boolean,
) : FeedRow

class ErrorRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val failureClass: String,
  val message: String,
  val atEpochMs: Long?,
) : FeedRow

class NoticeRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val level: NoticeLevel,
  val text: String,
  val mcpSignIn: McpSignIn? = null,
  val peerRequest: PeerRequest? = null,
) : FeedRow

enum class NoticeLevel { Info, Warning, Error }

class DividerRow(
  override val key: String,
  override val foldKey: String?,
  val kind: DividerKind,
  val label: FeedLabel,
  val active: Boolean,
  val failed: Boolean,
) : FeedRow

enum class DividerKind { NewSession, Compaction, ModelSwitch, Handoff, Fork, Other }

/** An item this build cannot draw yet. The UI shows a generic row that names it. */
class UnsupportedRow(
  override val key: String,
  override val foldKey: String?,
  val itemId: ItemId,
  val itemType: String,
  val title: FeedLabel,
) : FeedRow
