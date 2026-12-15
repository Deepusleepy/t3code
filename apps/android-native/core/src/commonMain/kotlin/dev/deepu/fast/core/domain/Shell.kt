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
  SettledAt, SettledOverride, UnsettledAt, SnoozedUntil, PinnedAt, PinOrderKey, ActiveOrderKey, Group, LastVisitedAt,
  DeletedAt;

  val bit: Long
    get() = 1L shl ordinal
}

data class PendingRequest(val id: RuntimeRequestId?, val kind: String, val createdAt: Timestamp)

data class ThreadGroup(val id: String?, val name: String?)

data class ThreadSummary(
  val id: ThreadId,
  val projectId: ProjectId,
  val title: String,
  val providerInstanceId: String?,
  val model: String?,
  val runtimeMode: String,
  val interactionMode: String,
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
  val itemCount: Int,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val archivedAt: Timestamp,
  val settledAt: Timestamp,
  val settledOverride: String?,
  val unsettledAt: Timestamp,
  val snoozedUntil: Timestamp,
  val pinnedAt: Timestamp,
  val pinOrderKey: String?,
  val activeOrderKey: String?,
  val group: ThreadGroup?,
  val lastVisitedAt: Timestamp,
  val deletedAt: Timestamp,
) {
  companion object {
    const val PREVIEW_LIMIT = 240
  }
}

/** The fields one `thread.patched` carried. Fields outside [present] hold placeholders and are never applied. */
class ThreadPatch(private val values: ThreadSummary, val present: Long) {
  fun has(field: ThreadField): Boolean = present and field.bit != 0L

  fun applyTo(base: ThreadSummary): ThreadSummary {
    val next = values
    return ThreadSummary(
      id = base.id,
      projectId = if (has(ThreadField.ProjectId)) next.projectId else base.projectId,
      title = if (has(ThreadField.Title)) next.title else base.title,
      providerInstanceId = if (has(ThreadField.ProviderInstanceId)) next.providerInstanceId else base.providerInstanceId,
      model = if (has(ThreadField.ModelSelection)) next.model else base.model,
      runtimeMode = if (has(ThreadField.RuntimeMode)) next.runtimeMode else base.runtimeMode,
      interactionMode = if (has(ThreadField.InteractionMode)) next.interactionMode else base.interactionMode,
      branch = if (has(ThreadField.Branch)) next.branch else base.branch,
      worktreePath = if (has(ThreadField.WorktreePath)) next.worktreePath else base.worktreePath,
      lineage = if (has(ThreadField.Lineage)) next.lineage else base.lineage,
      latestRunId = if (has(ThreadField.LatestRunId)) next.latestRunId else base.latestRunId,
      activeRunId = if (has(ThreadField.ActiveRunId)) next.activeRunId else base.activeRunId,
      status = if (has(ThreadField.Status)) next.status else base.status,
      blockedOnThreadWait = if (has(ThreadField.BlockedOnThreadWait)) next.blockedOnThreadWait else base.blockedOnThreadWait,
      latestRunRequestedAt = if (has(ThreadField.LatestRunRequestedAt)) next.latestRunRequestedAt else base.latestRunRequestedAt,
      latestRunStartedAt = if (has(ThreadField.LatestRunStartedAt)) next.latestRunStartedAt else base.latestRunStartedAt,
      latestRunCompletedAt = if (has(ThreadField.LatestRunCompletedAt)) next.latestRunCompletedAt else base.latestRunCompletedAt,
      latestRunCompletedAtKnown = has(ThreadField.LatestRunCompletedAt) || base.latestRunCompletedAtKnown,
      latestRunQuiet = if (has(ThreadField.LatestRunQuiet)) next.latestRunQuiet else base.latestRunQuiet,
      activityRunStartedAt = if (has(ThreadField.ActivityRunStartedAt)) next.activityRunStartedAt else base.activityRunStartedAt,
      lastError = if (has(ThreadField.LastError)) next.lastError else base.lastError,
      lastErrorClass = if (has(ThreadField.LastErrorClass)) next.lastErrorClass else base.lastErrorClass,
      pendingRequest = if (has(ThreadField.PendingRuntimeRequest)) next.pendingRequest else base.pendingRequest,
      pendingGuestMessageCount = if (has(ThreadField.PendingGuestMessageCount)) next.pendingGuestMessageCount else base.pendingGuestMessageCount,
      preview = if (has(ThreadField.LatestVisibleMessage)) next.preview else base.preview,
      latestUserMessageAt = if (has(ThreadField.LatestUserMessageAt)) next.latestUserMessageAt else base.latestUserMessageAt,
      backgroundTaskCount = if (has(ThreadField.PendingBackgroundTasks)) next.backgroundTaskCount else base.backgroundTaskCount,
      backgroundTaskNeedsUser = if (has(ThreadField.PendingBackgroundTasks)) next.backgroundTaskNeedsUser else base.backgroundTaskNeedsUser,
      itemCount = if (has(ThreadField.ItemCount)) next.itemCount else base.itemCount,
      createdAt = if (has(ThreadField.CreatedAt)) next.createdAt else base.createdAt,
      updatedAt = if (has(ThreadField.UpdatedAt)) next.updatedAt else base.updatedAt,
      archivedAt = if (has(ThreadField.ArchivedAt)) next.archivedAt else base.archivedAt,
      settledAt = if (has(ThreadField.SettledAt)) next.settledAt else base.settledAt,
      settledOverride = if (has(ThreadField.SettledOverride)) next.settledOverride else base.settledOverride,
      unsettledAt = if (has(ThreadField.UnsettledAt)) next.unsettledAt else base.unsettledAt,
      snoozedUntil = if (has(ThreadField.SnoozedUntil)) next.snoozedUntil else base.snoozedUntil,
      pinnedAt = if (has(ThreadField.PinnedAt)) next.pinnedAt else base.pinnedAt,
      pinOrderKey = if (has(ThreadField.PinOrderKey)) next.pinOrderKey else base.pinOrderKey,
      activeOrderKey = if (has(ThreadField.ActiveOrderKey)) next.activeOrderKey else base.activeOrderKey,
      group = if (has(ThreadField.Group)) next.group else base.group,
      lastVisitedAt = if (has(ThreadField.LastVisitedAt)) next.lastVisitedAt else base.lastVisitedAt,
      deletedAt = if (has(ThreadField.DeletedAt)) next.deletedAt else base.deletedAt,
    )
  }
}

/** [identityKnown] is false when the row left `repositoryIdentity` out, so a held identity may carry over. */
data class Project(
  val id: ProjectId,
  val title: String,
  val workspaceRoot: String,
  val repositoryIdentity: RawJson?,
  val identityKnown: Boolean,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
)

/** Keyset position in the settled list: (settledAt, threadId). */
data class SettledCursor(val settledAt: Timestamp, val threadId: ThreadId?)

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
