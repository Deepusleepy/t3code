package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.Timestamp

/** The thread list across every paired host, sorted by section and then by sort key. Two models are equal when they are the same revision. */
class ThreadListModel internal constructor(val revision: Long, private val sections: List<List<ThreadListRow>>, val shelf: SettledShelf, val attention: List<ThreadListRow> = emptyList()) {
  val waiting = attention.takeWhile { it.attention is Attention.Waiting }
  val badge = waiting.count { (it.attention as Attention.Waiting).signals.first().blocking }

  val rows: List<ThreadListRow> by lazy(LazyThreadSafetyMode.PUBLICATION) { sections.flatten() }

  val searchableRows: List<ThreadListRow>
    get() = if (shelf.beyondFrontier.isEmpty()) rows else rows + shelf.beyondFrontier

  fun section(section: ThreadListSection): List<ThreadListRow> = sections[section.ordinal]

  fun rowOf(ref: ThreadRef): ThreadListRow? = sections.firstNotNullOfOrNull { rows -> rows.firstOrNull { it.ref == ref } }

  override fun equals(other: Any?): Boolean = other is ThreadListModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

/** The Settled shelf as a whole. [total] counts the threads the hosts still hold back, beside the ones in the section. */
data class SettledShelf(
  val total: Int,
  val loading: Boolean,
  val failed: Boolean,
  private val unloaded: Map<EnvironmentId, Map<String, Int>> = emptyMap(),
  internal val beyondFrontier: List<ThreadListRow> = emptyList(),
) {
  fun remaining(host: EnvironmentId, project: ProjectId?): Int {
    val counts = unloaded[host].orEmpty()
    val missing = if (project == null) counts.values.sum() else counts[project.value] ?: 0
    return missing + beyondFrontier.count { it.ref.environmentId == host && (project == null || it.projectId == project) && it.attention !is Attention.Waiting }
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
  val attention: Attention? = null,
) {
  /** Snoozed until woken by hand: no time wakes it. */
  val snoozedIndefinitely: Boolean
    get() = snoozedUntilEpochMs?.let(::isIndefiniteSnooze) == true
}

/** The host's snooze with no wake time: 9999-12-31T23:59:59.000Z or later. */
fun isIndefiniteSnooze(untilEpochMs: Long): Boolean = untilEpochMs >= INDEFINITE_SNOOZE_MS

const val INDEFINITE_SNOOZE_MS = 253_402_300_799_000L

data class WaitingSignal(
  val owner: ThreadRef,
  val request: PendingRequest?,
  val at: Timestamp,
  val childTitle: String? = null,
  val guestCount: Int = 0,
  val taskId: String? = null,
) {
  val blocking: Boolean get() = request?.blocking != false
  val cardId get() = request?.takeUnless {
    it.kind == RequestKind.Unknown || it.kind == RequestKind.DynamicToolCall || it.kind == RequestKind.UserInput && it.userOnly
  }?.id
}

sealed interface Attention {
  data class Waiting(val signals: List<WaitingSignal>) : Attention
  data class Result(val run: RunId?, val at: Timestamp, val failed: Boolean) : Attention
}

internal val signalOrder = compareBy<WaitingSignal>({ !it.blocking }, { it.at }, { it.owner.threadId.value }, { it.request?.id?.value }, { it.taskId })

internal val attentionOrder = compareBy<ThreadListRow>(
  {
    when (val attention = it.attention) {
      is Attention.Waiting -> if (attention.signals.first().blocking) 0 else 1
      is Attention.Result -> if (attention.failed) 2 else 3
      null -> 4
    }
  },
  {
    when (val attention = it.attention) {
      is Attention.Waiting -> attention.signals.first().at.epochMs
      is Attention.Result -> -attention.at.epochMs
      null -> 0L
    }
  },
  { it.ref.environmentId.value },
  { it.ref.threadId.value },
)
