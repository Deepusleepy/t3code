package dev.deepu.fast.core.actions

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.RecordMap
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
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.effectiveRequest
import dev.deepu.fast.core.present.ThreadListPresenter

/** One command to the host about where a thread stands. The same step says what the host makes of the row, so the list shows it at the touch. */
internal sealed interface Step {
  /** [settledAt] is absent for now. */
  data class Settle(val settledAt: Timestamp = Timestamp.None) : Step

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

  /** Whether the thread is out of sight once this landed. */
  val putsAway: Boolean
    get() = this is Settle || this is Snooze || this === Archive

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
          pendingRequest = row.effectiveRequest?.takeIf { it.blocking },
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
          lastVisitedAtKnown = true,
          lastVisitedAt = if (completed.isPresent) Timestamp(completed.epochMs - 1) else row.lastVisitedAt,
          snoozedUntil = if (woke) Timestamp.None else row.snoozedUntil,
          snoozedAt = if (woke) Timestamp.None else row.snoozedAt,
        )
      }
      is Visit -> row.copy(lastVisitedAt = maxOf(row.lastVisitedAt, visitedAt), lastVisitedAtKnown = true)
      Archive -> row.copy(archivedAt = at, updatedAt = at)
      Unarchive -> row.copy(archivedAt = Timestamp.None, updatedAt = at)
    }

  suspend fun send(port: HostPort, session: SessionPort, thread: ThreadId, commandId: String, sentBefore: Boolean): Outcome<Dispatched> =
    when (this) {
      is Settle -> port.commandOn(session, PlainRpcs.settleThread, SettleThread(commandId, thread, settledAt = settledAt.iso()), sentBefore)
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

/** Whether a thread is at rest, at work, or has a message that waits for its turn. */
internal enum class Pace {
  Rests,
  Works,
  Queued;

  companion object {
    fun of(row: ThreadSummary): Pace = if (row.status == RunStatus.Queued) Queued else if (isAtWork(row)) Works else Rests
  }
}

/** Everything about a thread that a person would want to know before it goes out of sight. */
internal data class Seen(
  val userMessageAt: Timestamp,
  val run: String?,
  val pace: Pace,
  val endedAt: Timestamp,
  val failed: Boolean,
  val request: String?,
  val needsUser: Boolean,
  val needsUserAt: Timestamp,
  val guestMessages: Int,
  val childAsk: ChildAsk?,
) {
  /** Whether [now] holds something new. What was answered elsewhere since holds nothing back. */
  fun isBehind(now: Seen): Boolean =
    now.userMessageAt != userMessageAt || now.run != run || now.pace != pace || now.endedAt != endedAt || (now.failed && !failed) || (now.request != null && now.request != request) ||
      (now.needsUser && (!needsUser || now.needsUserAt != needsUserAt)) || now.guestMessages > guestMessages || (now.childAsk != null && now.childAsk != childAsk)

  companion object {
    fun of(row: ThreadSummary, childAsk: ChildAsk?): Seen =
      Seen(
        row.latestUserMessageAt, row.latestRunId?.value, Pace.of(row), row.latestRunCompletedAt, row.status == RunStatus.Failed, row.effectiveRequest?.id?.value,
        row.backgroundTaskNeedsUser, row.backgroundTaskNeedsUserAt, row.pendingGuestMessageCount, childAsk,
      )
  }
}

/** When the host put a thread where it stands. It tells one settling, snooze, pin or archiving from a later one that looks the same. */
internal data class Stamp(val settledAt: Timestamp, val unsettledAt: Timestamp, val snoozedAt: Timestamp, val pinnedAt: Timestamp, val archivedAt: Timestamp) {
  companion object {
    fun of(row: ThreadSummary): Stamp = Stamp(row.settledAt, row.unsettledAt, row.snoozedAt, row.pinnedAt, row.archivedAt)
  }
}

/** Whether an action still fits the thread it was made for. */
internal enum class Standing {
  Fits,

  /** Someone else already did the same. */
  AlreadySo,

  /** Something the user has not seen happened since. */
  Overtaken,
}

/**
 * The thread as the user saw it when they chose to act, checked before every step on the way to the host. [reach] lists where
 * it may stand: as it stood then, or as any of the steps leaves it, since an earlier try may have landed. [stamp] is set for
 * taking back a change the host has, so a later change of the same kind is left alone. Once the last step has landed there is
 * nothing left to hold back for news: sending again only fetches the host's answer.
 */
internal data class Expects(val reach: List<Placement>, val seen: Seen, val stamp: Stamp? = null) {
  fun standing(row: ThreadSummary, childAsk: ChildAsk?, steps: List<Step>, begun: Boolean, nowMs: Long): Standing {
    val stands = Placement.of(row).at(nowMs)
    val at = reach.indexOfFirst { it.at(nowMs) == stands }
    return when {
      at < 0 || (at == 0 && stamp != null && stamp != Stamp.of(row)) -> Standing.Overtaken
      at > 0 && !begun -> if (at == reach.lastIndex) Standing.AlreadySo else Standing.Overtaken
      (at == 0 || at < reach.lastIndex) && steps.any(Step::putsAway) && seen.isBehind(Seen.of(row, childAsk)) -> Standing.Overtaken
      else -> Standing.Fits
    }
  }

  companion object {
    fun of(row: ThreadSummary, seen: Seen, steps: List<Step>, at: Timestamp): Expects =
      Expects(steps.runningFold(row) { held, step -> step.on(held, at) }.map(Placement::of).distinct(), seen)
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
  if (stood.settled != ThreadListPresenter.isSettled(row)) take(if (stood.settled) Step.Settle(before.settledAt) else Step.Unsettle(before.unsettledAt))
  if (!stood.pinned && row.pinnedAt.isPresent) take(Step.Unpin)
  if (before.activeOrderKey != null && row.activeOrderKey == null && !stood.settled) take(Step.Place(before.activeOrderKey))
  if (stood.pinned && !row.pinnedAt.isPresent) take(Step.Pin(before.pinOrderKey))
  if (stood.snoozedUntilMs != Placement.of(row).at(at.epochMs).snoozedUntilMs) take(stood.snoozedUntilMs?.let { Step.Snooze(Timestamp(it)) } ?: Step.Wake)
  if (before.lastVisitedAt < row.lastVisitedAt && canBeUnread(row)) take(Step.MarkUnread)
  if (before.lastVisitedAt > row.lastVisitedAt) take(Step.Visit(before.lastVisitedAt))
}

/** What goes on in the threads inside one thread, at any depth, as the list knows them. */
internal class Inside(val atWork: Boolean, val delegatedAtWork: Boolean) {
  companion object {
    fun of(threads: RecordMap<ThreadSummary>?, thread: ThreadId): Inside {
      val below = HashMap<String, ArrayList<ThreadSummary>>()
      threads?.forEach { child ->
        val parent = child.lineage.parent?.takeIf { !child.lineage.listed && !child.archivedAt.isPresent && !child.deletedAt.isPresent }
        if (parent != null) below.getOrPut(parent.value, ::ArrayList).add(child)
      }
      val found = LinkedHashMap<String, ThreadSummary>()
      val open = ArrayDeque(listOf(thread.value))
      while (open.isNotEmpty()) for (child in below[open.removeFirst()].orEmpty()) if (child.id != thread && found.put(child.id.value, child) == null) open += child.id.value
      val delegated = below[thread.value].orEmpty().any { it.lineage.kind == LineageKind.Subagent && !it.createdByProvider && isAtWork(it) }
      return Inside(found.values.any { isAtWork(it) || it.backgroundTasks.isNotEmpty() }, delegated)
    }
  }
}

/** Why the host would refuse [step] on [row], or what [step] would hide from the user, as far as this device can tell, or null. */
internal fun obstacle(step: Step, row: ThreadSummary, childAsk: ChildAsk?, delegatedAtWork: Boolean, unsent: Boolean, nowMs: Long): ActionFailure? {
  val asks = row.effectiveRequest
  return when (step) {
    is Step.Settle ->
      when {
        asks?.blocking == true || row.backgroundTaskNeedsUser -> ActionFailure.AsksYou
        isAtWork(row) || row.backgroundTaskHolds -> ActionFailure.Working
        unsent -> ActionFailure.Unsent
        else -> null
      }
    is Step.Snooze ->
      when {
        (asks != null && asks.kind != RequestKind.UserInput) || childAsk != null -> ActionFailure.AsksYou
        row.pendingGuestMessageCount > 0 -> ActionFailure.GuestWaits
        row.status == RunStatus.Queued -> ActionFailure.Working
        unsent -> ActionFailure.Unsent
        step.until.epochMs <= nowMs -> ActionFailure.TimePassed
        else -> null
      }
    Step.Archive ->
      when {
        row.status == RunStatus.Preparing || row.status == RunStatus.Starting || row.status == RunStatus.Running -> ActionFailure.Working
        delegatedAtWork -> ActionFailure.SubagentsWorking
        unsent -> ActionFailure.Unsent
        else -> null
      }
    else -> null
  }
}

private fun isAtWork(row: ThreadSummary): Boolean = row.status.let { it == RunStatus.Preparing || it == RunStatus.Queued || it == RunStatus.Starting || it == RunStatus.Running || it == RunStatus.Waiting }

internal fun canBeUnread(row: ThreadSummary): Boolean =
  row.latestRunCompletedAt.isPresent && row.status != RunStatus.Interrupted && row.status != RunStatus.Cancelled && row.status != RunStatus.RolledBack && !row.latestRunQuiet && !isAtWork(row) &&
    ThreadListPresenter.unseenResult(row) == null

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
