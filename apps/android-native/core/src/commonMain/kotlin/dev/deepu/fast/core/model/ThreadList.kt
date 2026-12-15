package dev.deepu.fast.core.model

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import kotlinx.serialization.Serializable

@Serializable
enum class ThreadListSection { Unsent, Pinned, Active, Working, Snoozed, Settled }

@Serializable
enum class RowStatus {
  Connecting,
  Approval,
  Input,
  NeedsYou,
  Request,
  Preparing,
  Working,
  Waiting,
  Failed,
  Limited,
  Done,
  Woke,
  Idle,
}

@Serializable
data class ThreadListRow(
  val ref: ThreadRef,
  val section: ThreadListSection,
  val sortKey: String,
  val title: String,
  val projectId: ProjectId,
  val projectTitle: String,
  val environmentLabel: String?,
  val providerInstanceId: String?,
  val providerLabel: String?,
  val status: RowStatus,
  val statusSinceEpochMs: Long?,
  val updatedAtEpochMs: Long,
  val settledAtEpochMs: Long?,
  val snoozedUntilEpochMs: Long?,
  val pinned: Boolean,
  val unread: Boolean,
  val errorText: String?,
  val groupName: String?,
  val previewText: String?,
)

@Serializable
data class ThreadListState(
  val rows: List<ThreadListRow>,
  val sectionCounts: Map<ThreadListSection, Int>,
  val sync: SyncState,
  val omittedOlderSettledCount: Int = 0,
)

@Serializable
enum class SyncState { Cached, Connecting, CatchingUp, Live, Offline, Failed }
