package dev.deepu.fast.core.domain

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId

/** The shell row keys the model reads. A patch marks which of them it carried, so absent and null stay distinct. */
enum class ThreadField {
  Id, ProjectId, Title, ProviderInstanceId, ModelSelection, RuntimeMode, InteractionMode, Branch, WorktreePath, Lineage,
  LatestRunId, ActiveRunId, Status, BlockedOnThreadWait, LatestRunRequestedAt, LatestRunStartedAt, LatestRunCompletedAt,
  LatestRunQuiet, ActivityRunStartedAt, LastError, LastErrorClass, PendingRuntimeRequest, PendingGuestMessageCount,
  LatestVisibleMessage, LatestUserMessageAt, PendingBackgroundTasks, ItemCount, CreatedAt, UpdatedAt, ArchivedAt,
  SettledAt, SettledOverride, UnsettledAt, SnoozedUntil, SnoozedAt, PinnedAt, PinOrderKey, ActiveOrderKey, Group, LastVisitedAt,
  DeletedAt, DelegatedFrom;

  val bit: Long
    get() = 1L shl ordinal
}

data class PendingRequest(val id: RuntimeRequestId, val kind: RequestKind, val createdAt: Timestamp)

data class ThreadGroup(val id: String?, val name: String?)

data class ThreadSummary(
  val id: ThreadId,
  val projectId: ProjectId,
  val title: String,
  val providerInstanceId: String?,
  val model: String?,
  val runtimeMode: RuntimeMode,
  val interactionMode: InteractionMode,
  val branch: String?,
  val worktreePath: String?,
  val lineage: Lineage,
  val latestRunId: RunId?,
  val activeRunId: RunId?,
  val status: RunStatus,
  val blockedOnThreadWait: Boolean,
  val latestRunRequestedAt: Timestamp,
  val latestRunStartedAt: Timestamp,
  val latestRunCompletedAt: Timestamp,
  /** False only for a host too old to send the field at all, which changes how unseen completions are judged. */
  val latestRunCompletedAtKnown: Boolean,
  val latestRunQuiet: Boolean,
  val activityRunStartedAt: Timestamp,
  val lastError: String?,
  val lastErrorClass: String?,
  val pendingRequest: PendingRequest?,
  val pendingGuestMessageCount: Int,
  val preview: String?,
  val latestUserMessageAt: Timestamp,
  val backgroundTaskCount: Int,
  val backgroundTaskNeedsUser: Boolean,
  val backgroundTaskNeedsUserAt: Timestamp = Timestamp.None,
  val itemCount: Int,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val archivedAt: Timestamp,
  val settledAt: Timestamp,
  val settledOverride: SettledOverride?,
  val unsettledAt: Timestamp,
  val snoozedUntil: Timestamp,
  val snoozedAt: Timestamp = Timestamp.None,
  val pinnedAt: Timestamp,
  val pinOrderKey: String?,
  val activeOrderKey: String?,
  val group: ThreadGroup?,
  val lastVisitedAt: Timestamp,
  val deletedAt: Timestamp,
  val delegatedFrom: Boolean = false,
) {
  companion object {
    const val PREVIEW_LIMIT = 240
  }
}

/** The fields one `thread.patched` carried. A field it left out keeps the held value, so absent and null stay distinct. */
interface ThreadPatch {
  fun has(field: ThreadField): Boolean

  fun applyTo(base: ThreadSummary): ThreadSummary
}

data class Project(
  val id: ProjectId,
  val title: String,
  val workspaceRoot: String,
  val repositoryIdentity: RawJson?,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val archivedAt: Timestamp = Timestamp.None,
)

/** Keyset position in the settled list: (settledAt, threadId). */
data class SettledCursor(val settledAt: Timestamp, val threadId: ThreadId?)

/** One page returned by `orchestration.getOlderSettledThreads`. */
data class OlderSettledPage(
  val snapshotSeq: Seq,
  val threads: List<ThreadSummary>,
  val countsByProject: Map<String, Int>,
)

fun isOlderSettledThread(thread: ThreadSummary, before: Timestamp): Boolean =
  before.isPresent &&
    thread.archivedAt.epochMs == Timestamp.ABSENT &&
    thread.deletedAt.epochMs == Timestamp.ABSENT &&
    thread.lineage.listed &&
    !thread.delegatedFrom &&
    thread.settledOverride == SettledOverride.Settled &&
    thread.settledAt.isPresent &&
    thread.settledAt.epochMs < before.epochMs

fun atOrAboveSettledCursor(settledAt: Timestamp, threadId: ThreadId, cursor: SettledCursor): Boolean {
  if (!settledAt.isPresent || !cursor.settledAt.isPresent) return true
  if (settledAt.epochMs > cursor.settledAt.epochMs) return true
  if (settledAt.epochMs < cursor.settledAt.epochMs) return false
  val cutId = cursor.threadId ?: return true
  return threadId.value <= cutId.value
}

fun settledCursorMax(a: SettledCursor, b: SettledCursor): SettledCursor {
  if (a.settledAt.epochMs != b.settledAt.epochMs) return if (a.settledAt.epochMs > b.settledAt.epochMs) a else b
  val aid = a.threadId?.value
  val bid = b.threadId?.value
  if (aid == null) return b
  if (bid == null) return a
  return if (aid <= bid) a else b
}

/** Settled threads the snapshot left out: where the cut is and how many each project has. */
data class OlderSettled(
  val before: Timestamp,
  val asOfSeq: Seq,
  val countsByProject: Map<String, Int>,
  val next: SettledCursor?,
  val load: LoadState,
)

/**
 * The thread list of one environment. A thread missing from [threads] was archived, deleted or
 * never listed: removal is not deletion, and only thread detail can say a thread is gone.
 */
data class ShellState(
  val projects: RecordMap<Project>,
  val threads: RecordMap<ThreadSummary>,
  val olderSettled: OlderSettled?,
  val family: Map<String, LoadState>,
  val cursor: Seq,
) {
  companion object {
    val Empty = ShellState(RecordMap.empty(), RecordMap.empty(), null, emptyMap(), Seq.None)
  }
}
