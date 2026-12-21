package dev.deepu.fast.core.present

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.Timestamp

/** Summary of older settled threads omitted from the shell snapshot across all hosts. */
data class OlderSettledSummary(
  val unloadedCount: Int = 0,
  val hasMore: Boolean = false,
  val loading: Boolean = false,
  val failed: Boolean = false,
) {
  companion object {
    val None = OlderSettledSummary()
  }
}

/** Pre-grouped, pre-sorted rows for every section. */
class ThreadListSections internal constructor(private val lists: Array<out List<ThreadListRow>>) {
  operator fun get(section: ThreadListSection): List<ThreadListRow> = lists[section.ordinal]

  val totalSize: Int = lists.sumOf { it.size }

  internal fun raw(ordinal: Int): List<ThreadListRow> = lists[ordinal]

  internal fun sameContentAs(other: ThreadListSections): Boolean {
    for (i in lists.indices) {
      val a = lists[i]
      val b = other.lists[i]
      if (a !== b && a != b) return false
    }
    return true
  }

  companion object {
    val Empty = ThreadListSections(Array(ThreadListSection.entries.size) { emptyList() })
  }
}

private class ConcatSectionsList(private val sections: ThreadListSections) : AbstractList<ThreadListRow>(), RandomAccess {
  override val size: Int = sections.totalSize

  override fun get(index: Int): ThreadListRow {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index, size $size")
    var remaining = index
    for (i in 0 until SECTION_COUNT) {
      val part = sections.raw(i)
      val len = part.size
      if (remaining < len) return part[remaining]
      remaining -= len
    }
    throw IndexOutOfBoundsException("index $index, size $size")
  }
}

private const val SECTION_COUNT = 6

/** The thread list across every paired host, sorted by section and then by sort key. Two models are equal when they are the same revision. */
class ThreadListModel internal constructor(
  val revision: Long,
  val sections: ThreadListSections,
  val anyTicking: Boolean,
  val olderSettled: OlderSettledSummary = OlderSettledSummary.None,
) {
  val rows: List<ThreadListRow> = singleOrConcat(sections)

  fun section(section: ThreadListSection): List<ThreadListRow> = sections[section]

  fun rowOf(ref: ThreadRef): ThreadListRow? {
    for (i in 0 until SECTION_COUNT) {
      val part = sections.raw(i)
      for (j in part.indices) {
        val row = part[j]
        if (row.ref == ref) return row
      }
    }
    return null
  }

  override fun equals(other: Any?): Boolean = other is ThreadListModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()

  companion object {
    fun empty(revision: Long): ThreadListModel = ThreadListModel(revision, ThreadListSections.Empty, anyTicking = false, OlderSettledSummary.None)

    private fun singleOrConcat(sections: ThreadListSections): List<ThreadListRow> {
      if (sections.totalSize == 0) return emptyList()
      var only: List<ThreadListRow>? = null
      for (i in 0 until SECTION_COUNT) {
        val part = sections.raw(i)
        if (part.isEmpty()) continue
        if (only == null) only = part else return ConcatSectionsList(sections)
      }
      return only ?: emptyList()
    }
  }
}

internal sealed interface SectionDelta {
  data object Unchanged : SectionDelta

  class Single(val removed: ThreadListRow?, val added: ThreadListRow?) : SectionDelta

  data object Rebuilt : SectionDelta
}

internal class HostListOutput(
  val revision: Long,
  val basedOnRevision: Long,
  val model: ThreadListModel,
  val persistentSections: Array<PersistentSortedList<ThreadListRow>>,
  val deltas: Array<SectionDelta>,
  val olderSettledBefore: Timestamp = Timestamp.None,
  val olderSettledTotalCount: Int = 0,
  val loadedOlderSettledCount: Int = 0,
  val olderSettledFrontier: SettledCursor? = null,
  val olderSettledLoading: Boolean = false,
  val olderSettledFailed: Boolean = false,
) {
  companion object {
    private val EMPTY_PERSISTENT = Array<PersistentSortedList<ThreadListRow>>(SECTION_COUNT) { PersistentSortedList.empty() }
    private val REBUILT = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Rebuilt }

    fun empty(revision: Long): HostListOutput = HostListOutput(revision, 0L, ThreadListModel.empty(revision), EMPTY_PERSISTENT, REBUILT)
  }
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

