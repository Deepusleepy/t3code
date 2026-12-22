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
  DeletedAt, DelegatedFrom, CreationSource, ActivityRunStatus;

  val bit: Long
    get() = 1L shl ordinal
}

/** [userOnly] marks a card only the user can answer, never a coordinating agent. [blocking] is false for a question the agent went on without. */
data class PendingRequest(val id: RuntimeRequestId, val kind: RequestKind, val createdAt: Timestamp, val userOnly: Boolean = false, val blocking: Boolean = true)

data class ThreadGroup(val id: String?, val name: String?)

enum class BackgroundKind {
  Command,
  Monitor,
  Subagent,
  Task,

  /** The host itself watches a pull request for the thread. No stop of a run ends it. */
  PullRequestWatch,
}

/** Work a thread left running after its turn. [childThread] is the thread that does it, when it has its own. */
data class BackgroundTask(val id: String, val kind: BackgroundKind, val label: String?, val childThread: ThreadId?, val needsUser: Boolean)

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
  /** Whether a run is at work now, or null from a host too old to say, where [status] tells instead. */
  val activityLive: Boolean?,
  val lastError: String?,
  val lastErrorClass: String?,
  val pendingRequest: PendingRequest?,
  val pendingGuestMessageCount: Int,
  val preview: String?,
  val latestUserMessageAt: Timestamp,
  val backgroundTasks: List<BackgroundTask>,
  val backgroundTaskNeedsUser: Boolean,
  val backgroundTaskNeedsUserAt: Timestamp = Timestamp.None,
  /** Whether settling would end background work the agent waits for. A dev server or a watcher it left running is not that. */
  val backgroundTaskHolds: Boolean = false,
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
  /** A subagent the provider itself started; it asks on its parent, never on its own. */
  val createdByProvider: Boolean = false,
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

/** The list without the rows only a page brought in, which are left to be read again. A row above a hidden child stays. */
fun ShellState.withoutPages(paged: Set<String>): ShellState {
  val older = olderSettled ?: return this
  val dropped = HashSet(paged)
  if (dropped.isNotEmpty()) {
    threads.forEach {
      if (it.lineage.listed) return@forEach
      it.lineage.parent?.let { parent -> dropped -= parent.value }
      dropped -= it.lineage.root.value
    }
  }
  return copy(threads = threads.removeAll(dropped), olderSettled = older.copy(next = SettledCursor(older.before, null)))
}
