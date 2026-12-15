package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.PendingCard
import kotlinx.serialization.json.JsonObject

/**
 * The seam between sync and feed derivation. Sync owns the reduced thread projection and hands
 * feed derivation an immutable view of it after every applied batch. Turn items stay raw JSON so
 * unknown fields survive; feed derivation decodes the variants it draws.
 */
data class FeedInput(
  val threadId: ThreadId,
  val visible: List<VisibleItem>,
  val runs: Map<RunId, RunInfo>,
  val messages: Map<MessageId, MessageInfo>,
  val runtimeRequests: Map<RuntimeRequestId, RuntimeRequestInfo>,
  val subagents: Map<String, JsonObject>,
  val hasOlderHistory: Boolean,
  /** Pending runtime-request and user-input items outside the visible window, oldest first. */
  val retainedRequests: List<VisibleItem> = emptyList(),
)

data class VisibleItem(
  val sourceThreadId: ThreadId,
  val sourceItemId: ItemId,
  val visibility: String,
  val item: JsonObject,
)

data class RunInfo(
  val id: RunId,
  val ordinal: Long,
  val status: String,
  val userMessageId: MessageId?,
  val providerInstanceId: String?,
  val requestedAtEpochMs: Long?,
  val startedAtEpochMs: Long?,
  val completedAtEpochMs: Long?,
)

data class MessageInfo(
  val id: MessageId,
  val runId: RunId?,
  val role: String,
  val text: String,
  val streaming: Boolean,
  val createdAtEpochMs: Long?,
  val updatedAtEpochMs: Long?,
  val attachments: List<JsonObject>,
)

data class RuntimeRequestInfo(
  val id: RuntimeRequestId,
  val kind: String,
  val status: String,
  val responseCapability: JsonObject?,
  val createdAtEpochMs: Long?,
)

data class FeedOutput(val rows: List<FeedRow>, val pending: List<PendingCard>)

/**
 * Pure and incremental. `previous` is the last output for the same thread; rows whose source did
 * not change must be returned as the same instances so the UI skips them.
 */
fun interface FeedDeriver {
  fun derive(input: FeedInput, previous: FeedOutput?): FeedOutput
}
