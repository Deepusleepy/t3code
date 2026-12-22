package dev.deepu.fast.core.actions

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.ArchiveThread
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.lane.wire.MarkThreadUnread
import dev.deepu.fast.core.lane.wire.PinThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.Present
import dev.deepu.fast.core.lane.wire.ReorderActiveThread
import dev.deepu.fast.core.lane.wire.SettleThread
import dev.deepu.fast.core.lane.wire.SnoozeThread
import dev.deepu.fast.core.lane.wire.TriageReason
import dev.deepu.fast.core.lane.wire.UnarchiveThread
import dev.deepu.fast.core.lane.wire.UnpinThread
import dev.deepu.fast.core.lane.wire.UnsettleThread
import dev.deepu.fast.core.lane.wire.UnsnoozeThread
import dev.deepu.fast.core.lane.wire.VisitThread
import dev.deepu.fast.core.present.ThreadListPresenter

/** One command to the host about where a thread stands. The same step says what the host makes of the row, so the list shows it at the touch. */
internal sealed interface Step {
  /** [settledAt] is absent for now. */
  data class Settle(val run: RunId?, val settledAt: Timestamp = Timestamp.None) : Step

  /** [restored] is when the thread had last come back to the list, which orders it there. Null means it comes back now. */
  data class Unsettle(val restored: Timestamp? = null) : Step

  data class Snooze(val until: Timestamp) : Step

  data object Wake : Step

  data class Pin(val orderKey: String?) : Step

  data object Unpin : Step

  data class Place(val orderKey: String) : Step

  data object MarkUnread : Step

  data class Visit(val visitedAt: Timestamp) : Step

  data object Archive : Step

  data object Unarchive : Step

  /** [row] as the host makes it when this lands at [at]. */
  fun on(row: ThreadSummary, at: Timestamp): ThreadSummary =
    when (this) {
      is Settle -> {
        val already = row.settledOverride == SettledOverride.Settled && row.settledAt.isPresent && !row.pinnedAt.isPresent
        row.copy(
          settledOverride = SettledOverride.Settled,
          settledAt = if (already) row.settledAt else settledAt.orElse(at),
          unsettledAt = if (row.activeOrderKey == null) row.unsettledAt else Timestamp.None,
          pinnedAt = Timestamp.None,
          pinOrderKey = null,
          activeOrderKey = null,
          snoozedUntil = Timestamp.None,
          snoozedAt = Timestamp.None,
          updatedAt = if (already && !row.snoozedUntil.isPresent) row.updatedAt else at,
        )
      }
      is Unsettle -> {
        val already = row.settledOverride == SettledOverride.Active
        row.copy(settledOverride = SettledOverride.Active, settledAt = Timestamp.None, unsettledAt = if (already) row.unsettledAt else restored ?: at, updatedAt = if (already) row.updatedAt else at)
      }
      is Snooze -> row.copy(snoozedUntil = until, snoozedAt = at, updatedAt = at)
      Wake -> row.copy(snoozedUntil = Timestamp.None, snoozedAt = Timestamp.None, updatedAt = if (row.snoozedUntil.isPresent) at else row.updatedAt)
      is Pin -> {
        val settled = row.settledOverride == SettledOverride.Settled
        val pinned = row.pinnedAt.isPresent
        row.copy(
          pinnedAt = if (pinned) row.pinnedAt else at,
          pinOrderKey = if (pinned) row.pinOrderKey else orderKey,
          settledOverride = if (settled) SettledOverride.Active else row.settledOverride,
          settledAt = if (settled) Timestamp.None else row.settledAt,
          unsettledAt = if (settled) at else row.unsettledAt,
          snoozedUntil = Timestamp.None,
          snoozedAt = Timestamp.None,
          updatedAt = if (pinned && !settled && !row.snoozedUntil.isPresent) row.updatedAt else at,
        )
      }
      Unpin -> row.copy(pinnedAt = Timestamp.None, pinOrderKey = null, updatedAt = if (row.pinnedAt.isPresent) at else row.updatedAt)
      is Place -> row.copy(activeOrderKey = orderKey)
      MarkUnread -> {
        val woke = row.snoozedUntil.isPresent && row.snoozedUntil <= at
        val completed = row.latestRunCompletedAt
        row.copy(
          lastVisitedAt = if (completed.isPresent) Timestamp(completed.epochMs - 1) else row.lastVisitedAt,
          snoozedUntil = if (woke) Timestamp.None else row.snoozedUntil,
          snoozedAt = if (woke) Timestamp.None else row.snoozedAt,
        )
      }
      is Visit -> row.copy(lastVisitedAt = maxOf(row.lastVisitedAt, visitedAt))
      Archive -> row.copy(archivedAt = at, updatedAt = at)
      Unarchive -> row.copy(archivedAt = Timestamp.None, updatedAt = at)
    }

  suspend fun send(port: HostPort, session: SessionPort, thread: ThreadId, commandId: String, sentBefore: Boolean): Outcome<Dispatched> =
    when (this) {
      is Settle -> port.commandOn(session, PlainRpcs.settleThread, SettleThread(commandId, thread, run?.value, settledAt.iso()), sentBefore)
      is Unsettle -> port.commandOn(session, PlainRpcs.unsettleThread, UnsettleThread(commandId, thread, TriageReason.User, restored?.let { Present(it.iso()) }), sentBefore)
      is Snooze -> port.commandOn(session, PlainRpcs.snoozeThread, SnoozeThread(commandId, thread, isoInstant(until.epochMs)), sentBefore)
      Wake -> port.commandOn(session, PlainRpcs.unsnoozeThread, UnsnoozeThread(commandId, thread, TriageReason.User), sentBefore)
      is Pin -> port.commandOn(session, PlainRpcs.pinThread, PinThread(commandId, thread, orderKey), sentBefore)
      Unpin -> port.commandOn(session, PlainRpcs.unpinThread, UnpinThread(commandId, thread), sentBefore)
      is Place -> port.commandOn(session, PlainRpcs.reorderActiveThread, ReorderActiveThread(commandId, thread, orderKey), sentBefore)
      MarkUnread -> port.commandOn(session, PlainRpcs.markThreadUnread, MarkThreadUnread(commandId, thread), sentBefore)
      is Visit -> port.commandOn(session, PlainRpcs.visitThread, VisitThread(commandId, thread, isoInstant(visitedAt.epochMs)), sentBefore)
      Archive -> port.commandOn(session, PlainRpcs.archiveThread, ArchiveThread(commandId, thread), sentBefore)
      Unarchive -> port.commandOn(session, PlainRpcs.unarchiveThread, UnarchiveThread(commandId, thread), sentBefore)
    }

  companion object {
    private fun Timestamp.iso(): String? = if (isPresent) isoInstant(epochMs) else null
  }
}

/** Where a thread stands, as far as an action on it cares. Order keys are left out: dragging a neighbor rewrites them. */
internal data class Placement(val settled: Boolean, val pinned: Boolean, val snoozedUntilMs: Long?) {
  fun at(nowMs: Long): Placement = if (snoozedUntilMs == null || snoozedUntilMs > nowMs) this else copy(snoozedUntilMs = null)

  companion object {
    fun of(row: ThreadSummary): Placement = Placement(ThreadListPresenter.isSettled(row), row.pinnedAt.isPresent, row.snoozedUntil.takeIf { it.isPresent }?.epochMs)
  }
}

/**
 * What must still hold when an action finally leaves this device. [reach] lists where the thread may stand: as the user saw
 * it, or as any of the steps leaves it, since an earlier try may have landed. The rest is what the user had seen of the work.
 */
internal data class Expects(val reach: List<Placement>, val userMessageAt: Timestamp, val request: String?, val run: String?) {
  fun hold(row: ThreadSummary, steps: List<Step>, nowMs: Long): Boolean {
    if (reach.none { it.at(nowMs) == Placement.of(row).at(nowMs) }) return false
    val leaves = steps.any { it is Step.Settle || it === Step.Archive }
    if (!leaves && steps.none { it is Step.Snooze }) return true
    return row.latestUserMessageAt == userMessageAt && row.pendingRequest?.id?.value == request && (!leaves || row.latestRunId?.value == run)
  }

  companion object {
    fun of(row: ThreadSummary, steps: List<Step>, at: Timestamp): Expects =
      Expects(steps.runningFold(row) { held, step -> step.on(held, at) }.map(Placement::of).distinct(), row.latestUserMessageAt, row.pendingRequest?.id?.value, row.latestRunId?.value)
  }
}

internal fun List<Step>.on(row: ThreadSummary, at: Timestamp): ThreadSummary = fold(row) { held, step -> step.on(held, at) }

/** The steps that bring a thread from [after] back to where it stood in [before]. */
internal fun stepsBack(before: ThreadSummary, after: ThreadSummary, at: Timestamp): List<Step> = buildList {
  var row = after
  fun take(step: Step) {
    add(step)
    row = step.on(row, at)
  }
  if (before.archivedAt.isPresent != row.archivedAt.isPresent) take(if (before.archivedAt.isPresent) Step.Archive else Step.Unarchive)
  val stood = Placement.of(before).at(at.epochMs)
  if (stood.settled != ThreadListPresenter.isSettled(row)) take(if (stood.settled) Step.Settle(before.latestRunId, before.settledAt) else Step.Unsettle(before.unsettledAt))
  if (!stood.pinned && row.pinnedAt.isPresent) take(Step.Unpin)
  if (before.activeOrderKey != null && row.activeOrderKey == null && !stood.settled) take(Step.Place(before.activeOrderKey))
  if (stood.pinned && !row.pinnedAt.isPresent) take(Step.Pin(before.pinOrderKey))
  if (stood.snoozedUntilMs != Placement.of(row).at(at.epochMs).snoozedUntilMs) take(stood.snoozedUntilMs?.let { Step.Snooze(Timestamp(it)) } ?: Step.Wake)
  if (before.lastVisitedAt > row.lastVisitedAt) take(Step.Visit(before.lastVisitedAt))
}

/** Why the host would refuse [step] on [row], as far as this device can tell, or null. */
internal fun obstacle(step: Step, row: ThreadSummary, unsent: Boolean, nowMs: Long): ActionFailure? {
  val asks = row.pendingRequest
  return when (step) {
    is Step.Settle ->
      when {
        asks != null -> ActionFailure.AsksYou
        isAtWork(row) || row.backgroundTaskCount > 0 -> ActionFailure.Working
        unsent -> ActionFailure.Unsent
        else -> null
      }
    is Step.Snooze ->
      when {
        asks != null && asks.kind != RequestKind.UserInput -> ActionFailure.AsksYou
        step.until.epochMs <= nowMs -> ActionFailure.TimePassed
        else -> null
      }
    Step.Archive -> if (isAtWork(row)) ActionFailure.Working else if (unsent) ActionFailure.Unsent else null
    else -> null
  }
}

private fun isAtWork(row: ThreadSummary): Boolean = row.status.let { it == RunStatus.Preparing || it == RunStatus.Queued || it == RunStatus.Starting || it == RunStatus.Running || it == RunStatus.Waiting }

internal fun canBeUnread(row: ThreadSummary): Boolean =
  row.latestRunCompletedAt.isPresent && row.status != RunStatus.Interrupted && row.status != RunStatus.Cancelled && !row.latestRunQuiet && !isAtWork(row) &&
    !ThreadListPresenter.unseenCompletion(row)

/** The key that sorts above [first], as every T3 client makes it, or null when [first] cannot be read. */
internal fun keyAbove(first: String?): String? {
  val tier = if (first != null && first.startsWith(LEADING_TIER)) LEADING_TIER else ""
  val below = first.orEmpty().removePrefix(tier)
  if (first != null && (below.isEmpty() || below.any { it !in 'a'..'z' } || below.last() == 'a')) return null
  val lead = below.takeWhile { it == 'a' }
  val next = below.drop(lead.length)
  val digit = if (next.isEmpty()) DIGITS else next[0] - 'a'
  val key =
    when {
      digit > 1 -> ('a' + (digit + 1) / 2).toString()
      next.length > 1 -> next.take(1)
      else -> "an"
    }
  return tier + lead + key
}

private const val LEADING_TIER = "0"
private const val DIGITS = 26
