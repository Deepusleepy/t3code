package dev.deepu.fast.core.present

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef

/** The thread list across every paired host, sorted by section and then by sort key. Two models are equal when they are the same revision. */
class ThreadListModel internal constructor(val revision: Long, private val sections: List<List<ThreadListRow>>, val shelf: SettledShelf) {
  val rows: List<ThreadListRow> by lazy(LazyThreadSafetyMode.PUBLICATION) { sections.flatten() }

  fun section(section: ThreadListSection): List<ThreadListRow> = sections[section.ordinal]

  fun rowOf(ref: ThreadRef): ThreadListRow? = sections.firstNotNullOfOrNull { rows -> rows.firstOrNull { it.ref == ref } }

  override fun equals(other: Any?): Boolean = other is ThreadListModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

/** The Settled shelf as a whole. [total] counts the threads the hosts still hold back, beside the ones in the section. */
data class SettledShelf(val total: Int, val loading: Boolean, val failed: Boolean)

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

/**
 * [title] is null for a thread the list knows only by its unsent messages. [pending] is true while
 * a thread action on this row has not been accepted by the host yet; the row already shows its result.
 */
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
  val pending: Boolean = false,
  /** False while the thread is known only from an unsent message: the host has no thread to act on yet. */
  val onHost: Boolean = true,
) {
  /** Snoozed until woken by hand: no time wakes it. */
  val snoozedIndefinitely: Boolean
    get() = snoozedUntilEpochMs?.let(::isIndefiniteSnooze) == true
}

/** The host's snooze with no wake time: 9999-12-31T23:59:59.000Z or later. */
fun isIndefiniteSnooze(untilEpochMs: Long): Boolean = untilEpochMs >= INDEFINITE_SNOOZE_MS

private const val INDEFINITE_SNOOZE_MS = 253_402_300_799_000L
