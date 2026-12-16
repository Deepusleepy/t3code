package dev.deepu.fast.core.present

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef

/** The thread list across every paired host, sorted by section and then by sort key. Two models are equal when they are the same revision. */
class ThreadListModel internal constructor(val revision: Long, val rows: List<ThreadListRow>) {
  override fun equals(other: Any?): Boolean = other is ThreadListModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

enum class ThreadListSection { Unsent, Pinned, Active, Working, Snoozed, Settled }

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

/** [title] is null for a thread the list knows only by its unsent messages. */
data class ThreadListRow(
  val ref: ThreadRef,
  val section: ThreadListSection,
  val sortKey: String,
  val title: String?,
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
