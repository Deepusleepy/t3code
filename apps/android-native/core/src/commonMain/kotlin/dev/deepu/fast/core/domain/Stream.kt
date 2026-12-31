package dev.deepu.fast.core.domain

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId

data class EventMeta(val threadId: ThreadId, val occurredAt: Timestamp, val cleanup: Boolean)

/** How a thread-record event moves the thread's activity time. */
enum class ThreadActivity {
  Occurred,
  OwnUpdatedAt,
  Silent,
}

sealed interface ThreadEvent {
  val meta: EventMeta

  data class ThreadReplaced(override val meta: EventMeta, val thread: ThreadMeta, val activity: ThreadActivity) : ThreadEvent

  /** The thread is gone. Every later value only advances the sequence. */
  data class ThreadDeleted(override val meta: EventMeta, val thread: ThreadMeta) : ThreadEvent

  data class VisitRecorded(override val meta: EventMeta, val lastVisitedAt: Timestamp) : ThreadEvent

  data class RunUpdated(override val meta: EventMeta, val run: Run) : ThreadEvent

  data class AttemptUpdated(override val meta: EventMeta, val attempt: Attempt) : ThreadEvent

  data class ProviderThreadUpdated(
    override val meta: EventMeta,
    val id: String,
    val appThreadId: ThreadId?,
    val queuedPlaceholder: Boolean,
  ) : ThreadEvent

  data class SubagentUpdated(override val meta: EventMeta, val subagent: Subagent) : ThreadEvent

  data class RequestUpdated(override val meta: EventMeta, val request: RuntimeRequest) : ThreadEvent

  data class MessageUpdated(override val meta: EventMeta, val message: Message) : ThreadEvent

  data class PlanUpdated(override val meta: EventMeta, val plan: Plan) : ThreadEvent

  data class CheckpointCaptured(override val meta: EventMeta, val checkpoint: Checkpoint) : ThreadEvent

  data class ItemUpdated(override val meta: EventMeta, val item: TurnItem, val omission: Omission) : ThreadEvent

  /** A known event whose payload the model does not hold. [touches] says whether it still counts as activity. */
  data class Unreduced(override val meta: EventMeta, val type: String, val touches: Boolean) : ThreadEvent
}

enum class DeltaTarget {
  Message,
  TurnItem,
  Plan,
}

sealed interface ThreadStreamValue {
  /** [gapCursor] is set only when the host cut a hole into the window, which needs the history-gap opt-in. */
  data class Snapshot(val state: ThreadState, val gapCursor: String?, val eventLogId: String? = null) : ThreadStreamValue

  data class Event(val sequence: Seq, val event: ThreadEvent) : ThreadStreamValue

  /**
   * An event that only consumes its sequence: a type this build does not know, an item of one without a
   * usable header, or a record another thread owns.
   */
  data class UnknownEvent(val sequence: Seq, val type: String) : ThreadStreamValue

  data class TextDelta(
    val sequence: Seq,
    val target: DeltaTarget,
    val id: String,
    val mirrorItemId: ItemId?,
    val offset: Int,
    val chunk: String,
    val occurredAt: Timestamp,
    val updatedAt: Timestamp,
    val mirrorUpdatedAt: Timestamp,
    val done: Boolean,
  ) : ThreadStreamValue

  data class Synchronized(val eventLogId: String? = null) : ThreadStreamValue
}

/** One reply of older history. Records already held stay; a page never moves the live sequence. */
data class HistoryPage(
  val rows: List<ItemRef>,
  val items: Map<String, TurnItem>,
  val inherited: Map<String, TurnItem>,
  val messages: List<Message>,
  val subagents: List<Subagent>,
  val nextCursor: String?,
)

/** Where a shell delta places its thread. Anything but [Active] takes the thread off the active list. */
enum class ShellLocation {
  Active,
  Archive,
  Unknown,
}

sealed interface ShellStreamValue {
  data class Snapshot(
    val sequence: Seq,
    val projects: RecordMap<Project>,
    val threads: RecordMap<ThreadSummary>,
    val olderSettled: OlderSettled?,
    val eventLogId: String? = null,
  ) : ShellStreamValue

  /** Repository identities resolved after the list was sent. It enriches held projects and changes nothing else. */
  data class IdentityRefresh(val roots: List<String>, val projects: List<Project>) : ShellStreamValue

  data class ThreadUpdated(val sequence: Seq, val location: ShellLocation, val thread: ThreadSummary) : ShellStreamValue

  data class ThreadPatched(val sequence: Seq, val location: ShellLocation, val threadId: ThreadId, val patch: ThreadPatch) : ShellStreamValue

  data class ThreadRemoved(val sequence: Seq, val location: ShellLocation, val threadId: ThreadId, val deleted: Boolean = false) : ShellStreamValue

  data class ProjectUpdated(val sequence: Seq, val project: Project) : ShellStreamValue

  data class ProjectRemoved(val sequence: Seq, val projectId: ProjectId) : ShellStreamValue

  data class Cursor(val sequence: Seq) : ShellStreamValue

  data class Synchronized(val through: Seq, val eventLogId: String? = null) : ShellStreamValue

  data object SnapshotRequired : ShellStreamValue
}
