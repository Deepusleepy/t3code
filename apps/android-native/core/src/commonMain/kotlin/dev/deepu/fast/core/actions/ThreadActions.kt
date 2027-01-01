package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.ArchivedQuery
import dev.deepu.fast.core.lane.wire.DeleteThread
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.lane.wire.ForceStopOutcome
import dev.deepu.fast.core.lane.wire.ForceStopThread
import dev.deepu.fast.core.lane.wire.ForceStopped
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.RenameThread
import dev.deepu.fast.core.lane.wire.RetryPreparedRun
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.effectiveRequest
import dev.deepu.fast.core.present.over
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A change to one thread. The first ones move it and can be undone from [ActionsModel.done]. The UI confirms Delete first. */
sealed interface ThreadCommand {
  data object Settle : ThreadCommand

  data object Unsettle : ThreadCommand

  data class Snooze(val untilEpochMs: Long) : ThreadCommand

  data object Wake : ThreadCommand

  data object Pin : ThreadCommand

  data object Unpin : ThreadCommand

  data object MarkUnread : ThreadCommand

  data class MarkSeen(val result: Attention.Result, val bulk: Boolean = false) : ThreadCommand

  data object Archive : ThreadCommand

  data object Unarchive : ThreadCommand

  /** Takes back [of]. Only [dev.deepu.fast.core.runtime.T3Core.undo] makes one. */
  @ConsistentCopyVisibility
  data class Undo internal constructor(val of: ThreadCommand) : ThreadCommand

  data class Rename(val title: String) : ThreadCommand

  data object Delete : ThreadCommand

  /** [run] is the run the user saw ignore Stop; the host refuses once a newer run has started. */
  data class ForceStop(val run: RunId?) : ThreadCommand

  /** Prepares the workspace of [run] again and then starts it with its own first message. The host refuses while the run is under way. */
  data class RetrySetup(val run: RunId) : ThreadCommand
}

@JvmInline value class ActionId(val value: String)

/** [title] is the thread's title when the action began, for wording it. */
@ConsistentCopyVisibility
data class ActionState internal constructor(
  val id: ActionId,
  val ref: ThreadRef,
  val command: ThreadCommand,
  val title: String?,
  val phase: ActionPhase,
  internal val commandId: String,
  internal val effects: Effects,
  internal val work: Work? = null,
  /** Whether [work] may have left this device. */
  internal val begun: Boolean = false,
  /** Whether this device wrote [work] down, or null when it did not have to. Nothing leaves before that. */
  internal val kept: Deferred<Boolean>? = null,
  /** The note whose Undo this device could not write down. */
  internal val undo: DoneAction? = null,
  /** The name [work] is written down under. */
  internal val keptAs: ActionId = id,
) {
  val isUnderWay: Boolean
    get() = phase == ActionPhase.Sending || phase == ActionPhase.Waiting
}

sealed interface ActionPhase {
  /** The list already shows the result. */
  data object Sending : ActionPhase

  /** The host cannot be reached. The list shows the result, marked pending, and the action goes once the host is back, even after a restart. */
  data object Waiting : ActionPhase

  /**
   * The row is back as the host has it. [message] is the host's own words when it refused. Retry after a refusal sends a new
   * command, since the host answers a command it already refused the same way again. So does a setup retry, which the host only
   * takes from a run whose setup ended. Otherwise it sends the same command, which the host never applies twice.
   */
  data class Failed(val reason: ActionFailure, val message: String?) : ActionPhase

  /** What force stop did, for the user to read. [sharedWith] counts the other threads the agent process still works for. */
  data class Stopped(val outcome: StopOutcome, val sharedWith: Int) : ActionPhase
}

enum class ActionFailure {
  /** Nothing left this device. */
  Offline,

  /** The host said no and changed nothing. */
  Refused,

  /** It was sent and no answer came. The list shows what the host says. */
  Unconfirmed,

  /** This device's pairing may not do this. */
  NotPermitted,

  /** The host does not offer this. */
  Unsupported,

  /** The host answered with something this build cannot read. */
  Unreadable,

  /** The thread is working, so it has to stop first. The row never moved. */
  Working,

  /** The thread, or one inside it, waits for an answer from the user. The row never moved. */
  AsksYou,

  /** A guest's message waits for the user. The row never moved. */
  GuestWaits,

  /** Threads this one started are still working. The row never moved. */
  SubagentsWorking,

  /** A message to the thread has not left this device yet. The row never moved. */
  Unsent,

  /** The snooze would end in the past. */
  TimePassed,

  /** Something the user had not seen happened to the thread before this could go, so it was left as it is. */
  MovedOn,

  /** This device could not write it down, so nothing left it. */
  NotSaved,
}

enum class StopOutcome {
  /** The agent's own processes were killed. */
  Killed,

  /** The provider session was torn down or handed to a newer run. */
  Released,

  /** The turn ended; the host is still shutting the agent down. */
  Releasing,

  /** The turn ended; the agent process kept running because other threads use it. */
  Shared,

  /** The turn ended in a way this build does not know. */
  Other,
}

/** The newest thing the user did to a thread, for one line that says so. It is set at the touch when it can be undone, else once the host has it. */
@ConsistentCopyVisibility
data class DoneAction internal constructor(val id: ActionId, val ref: ThreadRef, val command: ThreadCommand, val title: String?, internal val before: ThreadSummary?, internal val after: ThreadSummary?, internal val seen: Seen? = null, internal val stamp: Stamp? = null) {
  val canUndo: Boolean
    get() = before != null && (command !is ThreadCommand.MarkSeen || after != null && canBeUnread(after))
}

/** Something that ends with a thread or goes with it, and that Undo does not bring back. */
enum class Stake {
  Work,
  Question,
  ChildQuestion,
  QueuedMessage,
  GuestMessage,
  GuestLink,
}

/**
 * What the user can do with a thread, as it was when they looked. [lead] is the one action a swipe gives: Settle, Unsettle or
 * Wake. A block says why the host would refuse; performing it anyway fails at once with that reason and moves nothing. The
 * stakes of an action are to be named before it happens. [snoozeHides] means a question would stay out of sight until then.
 */
@ConsistentCopyVisibility
data class ThreadChoices internal constructor(
  val title: String,
  val lead: ThreadCommand,
  val leadBlock: ActionFailure?,
  val leadStakes: Set<Stake>,
  val snooze: Boolean,
  val snoozeBlock: ActionFailure?,
  val snoozeHides: Boolean,
  val pin: ThreadCommand,
  val markUnread: Boolean,
  val archiveBlock: ActionFailure?,
  val archiveStakes: Set<Stake>,
  val deleteStakes: Set<Stake>,
  internal val row: ThreadSummary,
  internal val seen: Seen,
) {
  val markSeen: ThreadCommand.MarkSeen?
    get() = ThreadListPresenter.resultOf(row)?.let { ThreadCommand.MarkSeen(it) }

  internal fun block(command: ThreadCommand): ActionFailure? =
    when (command) {
      ThreadCommand.Settle -> leadBlock
      is ThreadCommand.Snooze -> snoozeBlock
      ThreadCommand.Archive -> archiveBlock
      else -> null
    }
}

/** Thread actions in flight, failed, or with a result to read. A plain success leaves [actions] at once. */
class ActionsModel internal constructor(val actions: List<ActionState>, internal val pending: List<Pending>, val done: DoneAction? = null) {
  fun of(id: ActionId): ActionState? = actions.firstOrNull { it.id == id }

  /**
   * The latest force stop on [ref] that still says something about [live], the thread's running turn. A result about an
   * earlier turn, or a finished stop the live turn has since contradicted (Stop failed, or it still is not responding), yields
   * to the live state, so the newest note wins.
   */
  fun forceStop(ref: ThreadRef, live: StopControl?): ActionState? {
    val last = actions.lastOrNull { it.ref == ref && it.command is ThreadCommand.ForceStop } ?: return null
    if (live == null || last.phase == ActionPhase.Sending) return last
    val run = (last.command as ThreadCommand.ForceStop).run
    if (run != null && run != live.run) return null
    if (last.phase is ActionPhase.Stopped && (live.unresponsive || live.operation?.canRetry == true)) return null
    return last
  }

  /** The latest try to set up [run]'s workspace again that is still going or did not go through. */
  fun retrySetup(ref: ThreadRef, run: RunId): ActionState? = actions.lastOrNull { it.ref == ref && it.command == ThreadCommand.RetrySetup(run) }

  internal fun listPatches(env: EnvironmentId): List<RowPatch> = pending.mapNotNull { if (it.env == env) it.patch else null }

  internal fun without(id: ActionId): ActionsModel = ActionsModel(actions.filter { it.id != id }, pending.filter { it.action != id }, done)
}

internal class Effects(val list: RowEffect?, val archive: RowEffect?)

internal class Pending(val action: ActionId, val env: EnvironmentId, val thread: ThreadId, val patch: RowPatch?, val archive: RowEffect?, val since: Seq)

/** The commands behind one action. [ids] names each step to the host for good, so sending all of them again changes nothing twice. */
internal data class Work(val steps: List<Step>, val ids: List<String>, val at: Timestamp, val expects: Expects, val undoes: ActionId?)

internal interface ArchivedSink {
  val env: EnvironmentId

  fun summary(thread: ThreadId): ThreadSummary?

  fun accepted(thread: ThreadId, effect: RowEffect)
}

/** Where actions under way are kept until they end, in the order they were made. Neither call waits; what they return says whether the write went through. All that is dropped together goes in one write. */
internal interface ActionShelf {
  fun keep(action: ActionState, owner: Owner): Deferred<Boolean>

  fun drop(ids: List<ActionId>): Deferred<Boolean>
}

internal class ActionHost(val generation: Any?, val port: HostPort, val engine: EnvironmentEngine, val canForceStop: () -> Boolean)

internal class ThreadActions(
  private val scope: CoroutineScope,
  private val lookup: (EnvironmentId, Any?) -> ActionHost?,
  private val newId: () -> String,
  private val nowMs: () -> Long,
  private val firstPinKey: () -> String?,
  private val shelf: ActionShelf,
  private val book: MutableStateFlow<ActionsModel> = MutableStateFlow(ActionsModel(emptyList(), emptyList())),
) {
  private sealed interface Result {
    class Accepted(val sequence: Seq) : Result

    class Ended(val phase: ActionPhase) : Result
  }

  private val forgotten = MutableStateFlow<Map<EnvironmentId, Any>>(emptyMap())
  private val sinks = MutableStateFlow<List<ArchivedSink>>(emptyList())
  private val jobs = MutableStateFlow<Map<EnvironmentId, Job>>(emptyMap())

  val model: StateFlow<ActionsModel> = book.asStateFlow()

  private fun hostOf(env: EnvironmentId) = lookup(env, forgotten.value[env])

  private fun ActionHost.forgotten() = forgotten.value[engine.owner.env] !== generation

  fun choices(ref: ThreadRef): ThreadChoices? {
    val host = hostOf(ref.environmentId) ?: return null
    val row = listed(ref, host) ?: return null
    val now = nowMs()
    val ask = askOf(ref, host)
    val inside = insideOf(ref, host)
    fun block(step: Step) = obstacle(step, row, ask, inside.delegatedAtWork, isUnsent(ref, host), now)
    val snoozed = ThreadListPresenter.isSnoozed(row, now, ask)
    val settled = ThreadListPresenter.isSettled(row)
    val lead = if (snoozed) ThreadCommand.Wake else if (settled) ThreadCommand.Unsettle else ThreadCommand.Settle
    val asks = row.effectiveRequest != null || row.backgroundTaskNeedsUser
    val guest = row.pendingGuestMessageCount > 0
    return ThreadChoices(
      title = row.title,
      lead = lead,
      leadBlock = if (lead == ThreadCommand.Settle) block(Step.Settle()) else null,
      leadStakes = if (lead == ThreadCommand.Settle) stakes(Stake.Work to (row.backgroundTasks.isNotEmpty()), Stake.Question to (row.effectiveRequest?.blocking == false), Stake.ChildQuestion to (ask != null), Stake.GuestMessage to guest) else emptySet(),
      snooze = !settled || snoozed,
      snoozeBlock = block(Step.Snooze(Timestamp(Long.MAX_VALUE))),
      snoozeHides = asks,
      pin = if (row.pinnedAt.isPresent) ThreadCommand.Unpin else ThreadCommand.Pin,
      markUnread = canBeUnread(row),
      archiveBlock = block(Step.Archive),
      archiveStakes =
        stakes(
          Stake.Work to (row.backgroundTasks.isNotEmpty()), Stake.Question to (row.effectiveRequest != null), Stake.ChildQuestion to (ask != null), Stake.QueuedMessage to (Pace.of(row) == Pace.Queued),
          Stake.GuestLink to (guest || host.engine.guestLinkUntil(ref.threadId).epochMs > now),
        ),
      deleteStakes = deleteStakes(row, inside),
      row = row,
      seen = Seen.of(row, ask),
    )
  }

  private fun stakes(vararg all: Pair<Stake, Boolean>): Set<Stake> = all.mapNotNullTo(LinkedHashSet()) { (stake, there) -> stake.takeIf { there } }

  private fun deleteStakes(row: ThreadSummary, inside: Inside): Set<Stake> = stakes(Stake.Work to (Pace.of(row) != Pace.Rests || row.backgroundTasks.isNotEmpty() || inside.atWork))

  private fun askOf(ref: ThreadRef, host: ActionHost): ChildAsk? = host.engine.hostThreads.childAsks().of(ref.threadId)

  private fun insideOf(ref: ThreadRef, host: ActionHost): Inside = Inside.of(host.engine.hostThreads.state?.threads, ref.threadId)

  private fun isUnsent(ref: ThreadRef, host: ActionHost): Boolean = ref.threadId.value in host.engine.hostThreads.unsent

  /** [choices] is what the user looked at when they chose. Without it they act on the thread as it is now. */
  fun perform(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices? = null): ActionId? {
    val host = hostOf(ref.environmentId) ?: return null
    return perform(ref, command, choices, host)
  }

  private fun perform(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices?, host: ActionHost): ActionId? {
    val live = listed(ref, host)
    val archived = sinks.value.firstNotNullOfOrNull { if (it.env == ref.environmentId) it.summary(ref.threadId) else null }
    val row = if (command == ThreadCommand.Unarchive) archived ?: live else live ?: archived
    if (command.moves) return choose(ref, command, choices, row, host)
    val title = row?.title
    val asked =
      when (command) {
        is ThreadCommand.Rename -> command.title.trim().takeIf { it.isNotEmpty() && it != title }?.let(ThreadCommand::Rename) ?: return null
        else -> command
      }
    val state = ActionState(ActionId(newId()), ref, asked, title, ActionPhase.Sending, newId(), effectsOf(asked))
    if (asked is ThreadCommand.ForceStop && !host.canForceStop()) return refuse(state, host, ActionFailure.Unsupported)
    if (asked == ThreadCommand.Delete && choices != null && (live == null || choices.seen.isBehind(Seen.of(live, askOf(ref, host))) || choices.deleteStakes != deleteStakes(live, insideOf(ref, host)))) return refuse(state, host, ActionFailure.MovedOn)
    return send(state, host)
  }

  private fun choose(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices?, now: ThreadSummary?, host: ActionHost): ActionId? {
    val row = choices?.row ?: now ?: return null
    val steps = stepsFor(command, row) ?: return null
    val at = Timestamp(nowMs())
    val ask = askOf(ref, host)
    val expects = Expects.of(row, choices?.seen ?: Seen.of(row, ask), steps, at)
    if (command is ThreadCommand.MarkSeen && !command.matches(now, ask, at.epochMs)) return null
    val standing = if (now == null) Standing.Overtaken else expects.standing(now, ask, steps, begun = false, at.epochMs)
    val blocked = choices?.block(command) ?: ActionFailure.MovedOn.takeIf { standing == Standing.Overtaken }
    if (blocked == null && standing == Standing.AlreadySo) return null
    return start(ref, command, steps, expects, now ?: row, at, host, blocked)
  }

  /** Takes back [id], the newest [DoneAction]. One that never left is simply gone. */
  fun undo(id: ActionId): ActionId? {
    val generations = forgotten.value
    val done = book.value.done?.takeIf { it.id == id && it.canUndo } ?: return null
    val host = lookup(done.ref.environmentId, generations[done.ref.environmentId]) ?: return null
    var called: ActionState? = null
    book.update { model ->
      if (host.forgotten() || model.done !== done) return null
      called = model.of(id)?.takeIf { it.isUnderWay && !it.begun }
      (if (called == null) model else model.without(id)).copy(done = null)
    }
    called?.let {
      callOff(it, done, host.generation)
      return null
    }
    return restore(done, host)
  }

  fun undoBulk(done: DoneAction): ActionId? {
    val host = hostOf(done.ref.environmentId) ?: return null
    return restore(done, host)
  }

  private fun restore(done: DoneAction, host: ActionHost): ActionId? {
    val after = done.after!!
    if (done.command is ThreadCommand.MarkSeen) {
      val current = listed(done.ref, host) ?: return null
      if (current.latestRunId != after.latestRunId || current.latestRunCompletedAt != after.latestRunCompletedAt || current.lastVisitedAt != after.lastVisitedAt) return null
    }
    val at = Timestamp(nowMs())
    val steps = stepsBack(done.before!!, after, at)
    if (steps.isEmpty()) return null
    return start(done.ref, ThreadCommand.Undo(done.command), steps, Expects.of(after, done.seen!!, steps, at).copy(stamp = done.stamp), after, at, host, undoes = done.id)
  }

  /** The row is back at once. When this device cannot write that down, the action would still go after a restart, so it stays under way and the Undo says that it failed. */
  private fun callOff(state: ActionState, done: DoneAction, generation: Any?) {
    nudge(state.ref.environmentId)
    val dropped = shelf.drop(listOf(state.keptAs))
    scope.launch {
      if (dropped.await()) return@launch
      val host = hostOf(state.ref.environmentId) ?: return@launch
      val again = state.copy(id = ActionId(newId()))
      val failed =
        ActionState(ActionId(newId()), state.ref, ThreadCommand.Undo(state.command), state.title, ActionPhase.Failed(ActionFailure.NotSaved, null), state.commandId, Effects(null, null), undo = done.copy(id = again.id))
      book.update {
        if (forgotten.value[state.ref.environmentId] !== generation) return@launch
        ActionsModel(it.actions + again + failed, it.pending + pendingOf(again, cursorOf(host)), it.done)
      }
      launchDelivery(again)
    }
  }

  fun retry(id: ActionId) {
    val generations = forgotten.value
    val state = book.value.of(id) ?: return
    val failed = state.phase as? ActionPhase.Failed ?: return
    val host = lookup(state.ref.environmentId, generations[state.ref.environmentId]) ?: return
    if (host.forgotten()) return
    if (state.command is ThreadCommand.ForceStop && !host.canForceStop()) return
    book.update { it.without(id) }
    val work = state.work
    if (state.undo != null) {
      book.update {
        if (host.forgotten()) return
        it.copy(done = state.undo)
      }
      undo(state.undo.id)
    } else if (work != null) {
      if (failed.reason.wantsNewCommand) sendAnew(state, work, host) else sendAgain(state, work, host)
    } else {
      val commandId = if (failed.reason == ActionFailure.Refused || state.command is ThreadCommand.RetrySetup) newId() else state.commandId
      send(state.copy(phase = ActionPhase.Sending, commandId = commandId), host, sentBefore = failed.reason == ActionFailure.Unconfirmed || failed.reason == ActionFailure.Unreadable)
    }
  }

  /** The host may have it already, so it goes under the ids it had. */
  private fun sendAgain(state: ActionState, work: Work, host: ActionHost) {
    val row = listed(state.ref, host)?.takeIf { state.command !is ThreadCommand.Undo && Placement.of(it) == work.expects.reach.first() }
    begin(state.copy(phase = ActionPhase.Sending), host, row?.let { DoneAction(state.id, state.ref, state.command, state.title, it, work.steps.on(it, work.at), work.expects.seen) })
  }

  /** The host never applied it, and answers its old ids the same way again. */
  private fun sendAnew(state: ActionState, work: Work, host: ActionHost) {
    if (state.command !is ThreadCommand.Undo && state.command != ThreadCommand.Unarchive) {
      perform(state.ref, state.command, null, host)
      return
    }
    val row = listed(state.ref, host)
    val expects = if (work.expects.stamp != null || row == null) work.expects else Expects.of(row, Seen.of(row, askOf(state.ref, host)), work.steps, work.at)
    val fresh = work.copy(ids = work.ids.map { newId() }, expects = expects, undoes = null)
    val id = ActionId(newId())
    begin(state.copy(id = id, keptAs = id, phase = ActionPhase.Sending, commandId = fresh.ids.first(), work = fresh, begun = false), host, done = null)
  }

  fun dismiss(id: ActionId) {
    book.update { model ->
      val rest = if (model.of(id)?.isUnderWay == false) model.without(id) else model
      if (rest.done?.id == id) rest.copy(done = null) else rest
    }
  }

  fun forget(env: EnvironmentId) {
    forgotten.update { it + (env to Any()) }
    stop(env)
    book.update { model -> ActionsModel(model.actions.filter { it.ref.environmentId != env }, model.pending.filter { it.env != env }, model.done?.takeIf { it.ref.environmentId != env }) }
  }

  /** Takes up what an earlier process left under way. Their hosts get them with [resume]. */
  fun restore(kept: List<ActionState>) = book.update { model -> ActionsModel(kept + model.actions, kept.map { pendingOf(it, Seq.None) } + model.pending, model.done) }

  /** Sends what [env] has not had yet over the engine it has now, and clears away what had ended. What went out over an earlier engine and cannot go again under its own ids is unconfirmed. */
  fun resume(env: EnvironmentId) {
    stop(env)
    book.update { model ->
      val actions = model.actions.filter { it.ref.environmentId != env || it.isUnderWay }.map { if (it.ref.environmentId == env && it.work == null) it.copy(phase = ActionPhase.Failed(ActionFailure.Unconfirmed, null)) else it }
      ActionsModel(actions, model.pending.filter { it.env != env || actions.any { action -> action.id == it.action && action.isUnderWay } }, model.done)
    }
    nudge(env)
    for (state in book.value.actions) if (state.ref.environmentId == env && state.work != null && state.isUnderWay) launchDelivery(state)
  }

  fun open(sink: ArchivedSink) = sinks.update { it + sink }

  fun close(sink: ArchivedSink) = sinks.update { it - sink }

  private fun stop(env: EnvironmentId) {
    jobs.value[env]?.cancel()
    jobs.update { it - env }
  }

  /** The thread as the list shows it, with everything the user did to it so far. */
  private fun listed(ref: ThreadRef, host: ActionHost): ThreadSummary? {
    val patches = book.value.listPatches(ref.environmentId).filter { it.thread == ref.threadId }
    return patches.over(host.engine.shell.value.state?.threads?.get(ref.threadId.value)?.takeIf(ThreadListPresenter::isListed))
  }

  private fun ThreadCommand.MarkSeen.matches(row: ThreadSummary?, ask: ChildAsk?, nowMs: Long): Boolean {
    if (row == null || !ThreadListPresenter.isListed(row) || ThreadListPresenter.resultOf(row) != result) return false
    return !bulk || (ask == null && row.effectiveRequest == null && !row.backgroundTaskNeedsUser && row.pendingGuestMessageCount == 0 && !ThreadListPresenter.isSnoozed(row, nowMs, ask))
  }

  private fun stepsFor(command: ThreadCommand, row: ThreadSummary): List<Step>? {
    val archived = row.archivedAt.isPresent
    val step =
      when (command) {
        ThreadCommand.Settle -> Step.Settle().takeUnless { ThreadListPresenter.isSettled(row) }
        ThreadCommand.Unsettle -> Step.Unsettle().takeIf { ThreadListPresenter.isSettled(row) }
        is ThreadCommand.Snooze -> Step.Snooze(Timestamp(command.untilEpochMs))
        ThreadCommand.Wake -> Step.Wake.takeIf { row.snoozedUntil.isPresent }
        ThreadCommand.Pin -> if (row.pinnedAt.isPresent) null else Step.Pin(keyAbove(firstPinKey()))
        ThreadCommand.Unpin -> Step.Unpin.takeIf { row.pinnedAt.isPresent }
        is ThreadCommand.MarkSeen -> Step.Visit(command.result.at).takeIf { ThreadListPresenter.resultOf(row) == command.result }
        ThreadCommand.MarkUnread -> Step.MarkUnread.takeIf { canBeUnread(row) }
        ThreadCommand.Archive -> return if (archived) null else listOf(Step.Archive)
        ThreadCommand.Unarchive -> return if (archived) listOf(Step.Unarchive) else null
        else -> null
      }
    return step?.takeUnless { archived }?.let(::listOf)
  }

  private fun start(
    ref: ThreadRef,
    command: ThreadCommand,
    steps: List<Step>,
    expects: Expects,
    row: ThreadSummary,
    at: Timestamp,
    host: ActionHost,
    blocked: ActionFailure? = null,
    undoes: ActionId? = null,
  ): ActionId? {
    if (host.forgotten()) return null
    val id = ActionId(newId())
    val work = Work(steps, steps.map { newId() }, at, expects, undoes)
    val state = ActionState(id, ref, command, row.title, ActionPhase.Sending, work.ids.first(), effectsOf(work, row), work)
    val refusal =
      blocked ?: if (host.engine.link.value == LinkState.Unauthorized) ActionFailure.NotPermitted
      else {
        val ask = askOf(ref, host)
        val delegated = Step.Archive in steps && insideOf(ref, host).delegatedAtWork
        steps.firstNotNullOfOrNull { obstacle(it, row, ask, delegated, isUnsent(ref, host), at.epochMs) }
      }
    if (refusal != null) return refuse(state, host, refusal)
    return begin(state, host, if (command is ThreadCommand.Undo || command is ThreadCommand.MarkSeen && command.bulk) null else DoneAction(id, ref, command, row.title, row, steps.on(row, at), expects.seen))
  }

  private fun refuse(state: ActionState, host: ActionHost, reason: ActionFailure): ActionId? {
    book.update { model ->
      if (host.forgotten()) return null
      ActionsModel(model.actions.filterNot { it.ref == state.ref && it.command == state.command && !it.isUnderWay } + state.copy(phase = ActionPhase.Failed(reason, null)), model.pending, model.done?.takeIf { state.work == null })
    }
    return state.id
  }

  private fun begin(action: ActionState, host: ActionHost, done: DoneAction?): ActionId? {
    if (host.forgotten()) return null
    val state = action.copy(kept = shelf.keep(action, host.engine.owner))
    book.update {
      if (host.forgotten()) return null
      ActionsModel(it.actions + state, it.pending + pendingOf(state, cursorOf(host)), done)
    }
    if (Step.MarkUnread in state.work!!.steps) host.engine.leaveUnread(state.ref.threadId)
    nudge(state.ref.environmentId)
    launchDelivery(state)
    return state.id
  }

  private fun cursorOf(host: ActionHost): Seq = host.engine.shell.value.state?.cursor ?: Seq.None

  private fun launchDelivery(state: ActionState) {
    scope.launch(jobOf(state.ref.environmentId)) { deliver(state) }
  }

  /** Takes one action to its host, however long that needs. It ends only when the host has it, refuses it, or no longer has the thread the user acted on. */
  private suspend fun deliver(state: ActionState) = coroutineScope {
    val host = hostOf(state.ref.environmentId) ?: return@coroutineScope
    val patience = launch {
      withTimeoutOrNull(PATIENCE_MS) { host.engine.link.first { it is LinkState.Offline || it == LinkState.Unauthorized } }
      waiting(state)
    }
    if (state.kept?.await() == false) {
      patience.cancel()
      return@coroutineScope ended(state, ActionPhase.Failed(ActionFailure.NotSaved, null))
    }
    book.first { model -> model.actions.takeWhile { it.id != state.id }.none { it.ref == state.ref && it.work != null && it.isUnderWay } }
    if (book.value.of(state.id) == null) return@coroutineScope patience.cancel()
    val since = cursorOf(host)
    val result = settled(state, host)
    patience.cancel()
    when (result) {
      null -> cameToNothing(state)
      is Result.Accepted -> accepted(state, host, result.sequence, since)
      is Result.Ended -> ended(state, result.phase)
    }
  }

  /** How the work of [state] ended on the host, or null when it changed nothing there. */
  private suspend fun settled(state: ActionState, host: ActionHost): Result? {
    val id = state.ref.threadId
    var silent = 0
    var tries = 0
    while (true) {
      val session = host.port.nextSession(after = null) {}
      val threads = host.engine.shell.first { it.isCurrent }.state!!.threads
      if (host.port.sessions.value !== session) continue
      val now = book.value.of(state.id) ?: return null
      val work = now.work!!
      val landed = book.value.pending.mapNotNull { pending -> pending.patch?.takeIf { it.accepted && it.thread == id && pending.env == state.ref.environmentId } }
      val row = landed.over(threads[id.value])
      if (work.steps.all { it is Step.Snooze && it.until.epochMs <= nowMs() }) return null
      val standing =
        when {
          Step.Unarchive in work.steps -> if (row != null && !row.archivedAt.isPresent) Standing.AlreadySo else if (archivedSince(id, work.expects.stamp, host)) Standing.Overtaken else Standing.Fits
          state.command is ThreadCommand.MarkSeen && !state.command.matches(row, askOf(state.ref, host), nowMs()) -> Standing.AlreadySo
          state.command is ThreadCommand.Undo && state.command.of is ThreadCommand.MarkSeen &&
            (row == null || work.expects.seen.isBehind(Seen.of(row, askOf(state.ref, host)))) -> Standing.Overtaken
          row == null -> Standing.Fits
          else -> work.expects.standing(row, askOf(state.ref, host), work.steps, now.begun, nowMs())
        }
      if (standing == Standing.AlreadySo) return null
      if (standing == Standing.Overtaken) return Result.Ended(ActionPhase.Failed(ActionFailure.MovedOn, null))
      if (!leaves(state)) return null
      when (val outcome = send(work, host.port, session, id)) {
        is Outcome.Ok -> return Result.Accepted(Seq(outcome.value.sequence))
        is Outcome.Refused -> return if (isSoAlready(outcome.message)) null else Result.Ended(ActionPhase.Failed(ActionFailure.Refused, refusalWords(outcome.message, id)))
        Outcome.NotPermitted -> return Result.Ended(ActionPhase.Failed(ActionFailure.NotPermitted, null))
        is Outcome.Unreadable -> return Result.Ended(ActionPhase.Failed(ActionFailure.Unreadable, null))
        Outcome.Offline, Outcome.Unconfirmed ->
          if (host.port.sessions.value === session && !session.ended.isCompleted && ++silent == SILENT_ANSWERS) return Result.Ended(ActionPhase.Failed(ActionFailure.Unconfirmed, null))
      }
      delay(RETRY_MS shl minOf(tries++, MAX_DOUBLINGS))
    }
  }

  /** Whether [thread] was archived again since the archiving that [stamp] is of. The host is asked only when this session has not heard. */
  private suspend fun archivedSince(thread: ThreadId, stamp: Stamp?, host: ActionHost): Boolean {
    val mine = stamp?.archivedAt?.takeIf { it.isPresent } ?: return false
    val now = host.engine.archivedAt(thread) ?: (host.port.call(archivedShell, ArchivedQuery(compactShell = true, compactIds = true)) as? Outcome.Ok)?.value?.threads?.get(thread.value)?.archivedAt
    return now != null && now != mine
  }

  private suspend fun send(work: Work, port: HostPort, session: SessionPort, thread: ThreadId): Outcome<Dispatched> {
    var last: Outcome<Dispatched> = Outcome.Offline
    for ((index, step) in work.steps.withIndex()) {
      last = step.send(port, session, thread, work.ids[index], sentBefore = true)
      if (last !is Outcome.Ok) break
    }
    return last
  }

  /** False when the user called the action off before anything left. */
  private fun leaves(state: ActionState): Boolean {
    var goes = false
    book.update { model ->
      goes = model.of(state.id) != null
      if (goes) model.with(state.id) { it.copy(begun = true) } else model
    }
    return goes
  }

  private fun waiting(state: ActionState) {
    book.update { model ->
      if (model.of(state.id)?.phase != ActionPhase.Sending) return@update model
      val marked = model.pending.map { if (it.action != state.id) it else Pending(it.action, it.env, it.thread, it.patch?.marked(true), it.archive, it.since) }
      ActionsModel(model.actions, marked, model.done).with(state.id) { it.copy(phase = ActionPhase.Waiting) }
    }
    nudge(state.ref.environmentId)
  }

  /** The host had it so without this action, or the user called it off. There is nothing to say and nothing to undo. */
  private fun cameToNothing(state: ActionState) {
    val env = state.ref.environmentId
    val called = book.value.of(state.id) == null
    var over: List<ActionState> = emptyList()
    book.update { model ->
      over = listOf(state) + model.actions.filter { it.work?.undoes == state.id }
      val rest = over.fold(model) { held, action -> held.without(action.id) }
      if (rest.done?.id == state.id) rest.copy(done = null) else rest
    }
    shelf.drop(over.map { it.keptAs })
    if (!called) state.effects.archive?.let { effect -> for (sink in sinks.value) if (sink.env == env) sink.accepted(state.ref.threadId, effect) }
    nudge(env)
  }

  private fun send(state: ActionState, host: ActionHost, sentBefore: Boolean = false): ActionId? {
    val env = state.ref.environmentId
    val shell = host.engine.shell.value.state
    val since = shell?.cursor ?: Seq.None
    val listed = shell?.threads?.get(state.ref.threadId.value)
    val pending = pendingOf(state, since)
    val job = jobOf(env)
    book.update {
      if (host.forgotten()) return null
      ActionsModel(it.actions + state, if (pending.patch == null && pending.archive == null) it.pending else it.pending + pending, it.done)
    }
    nudge(env)
    scope.launch(job) {
      when (val result = result(state, host.port, sentBefore)) {
        is Result.Accepted -> accepted(state, host, result.sequence, since)
        is Result.Ended -> {
          ended(state, result.phase)
          if (state.command is ThreadCommand.RetrySetup) leaveOnceOver(state, state.command.run, result.phase, host, listed)
        }
      }
    }
    return state.id
  }

  private fun accepted(state: ActionState, host: ActionHost, sequence: Seq, since: Seq) {
    val env = state.ref.environmentId
    if (state.work != null) shelf.drop(listOf(state.keptAs))
    val says = state.command is ThreadCommand.Rename || state.command == ThreadCommand.Delete
    book.update { model ->
      ActionsModel(
        model.actions.filter { it.id != state.id },
        model.pending.mapNotNull { if (it.action != state.id) it else it.patch?.let { patch -> Pending(it.action, env, it.thread, patch.accepted(sequence), null, it.since) } },
        if (says) DoneAction(state.id, state.ref, state.command, state.title, null, null) else model.done,
      )
    }
    state.effects.archive?.let { effect -> for (sink in sinks.value) if (sink.env == env) sink.accepted(state.ref.threadId, effect) }
    nudge(env)
    if (state.effects.list == null) return
    scope.launch(jobOf(env)) {
      host.engine.shell.first { view ->
        val cursor = view.state?.cursor
        cursor == null || cursor >= sequence || cursor < since
      }
      val thread = state.ref.threadId
      val stamp = if (state.work == null) null else host.engine.archivedAt(thread)?.let(::archivedStamp) ?: host.engine.shell.value.state?.threads?.get(thread.value)?.let(Stamp::of)
      book.update { model ->
        val actions = if (stamp == null) model.actions else model.actions.map { if (it.work?.undoes == state.id) it.copy(work = it.work.copy(expects = it.work.expects.copy(stamp = stamp))) else it }
        ActionsModel(actions, model.pending.filter { it.action != state.id }, if (model.done?.id == state.id) model.done.copy(stamp = stamp) else model.done)
      }
      nudge(env)
    }
  }

  /** The row goes back to what the host has. An action the user already took back ends without a word, and so does its undo. */
  private fun ended(state: ActionState, phase: ActionPhase) {
    var over: List<ActionState> = emptyList()
    book.update { model ->
      val undo = model.actions.firstOrNull { it.work?.undoes == state.id }
      over = listOfNotNull(state.takeIf { it.work != null }, undo)
      val rest = if (undo != null) model.without(undo.id).without(state.id) else ActionsModel(model.actions, model.pending.filter { it.action != state.id }, model.done).with(state.id) { it.copy(phase = phase) }
      if (rest.done?.id == state.id) rest.copy(done = null) else rest
    }
    if (over.isNotEmpty()) shelf.drop(over.map { it.keptAs })
    nudge(state.ref.environmentId)
  }

  private fun pendingOf(state: ActionState, since: Seq): Pending =
    Pending(state.id, state.ref.environmentId, state.ref.threadId, state.effects.list?.let { RowPatch(state.ref.threadId, it, null, marked = state.phase == ActionPhase.Waiting) }, state.effects.archive, since)

  /** The thread shows how its own setup goes, so a retry that did not go through is worth a line only until the thread moves on. */
  private suspend fun leaveOnceOver(state: ActionState, run: RunId, phase: ActionPhase, host: ActionHost, listed: ThreadSummary?) {
    host.engine.shell.first { view -> book.value.of(state.id)?.phase !== phase || view.state?.let { setupOver(it.threads[state.ref.threadId.value], run, listed) } == true }
    book.update { model -> if (model.of(state.id)?.phase === phase) model.without(state.id) else model }
  }

  private suspend fun result(state: ActionState, port: HostPort, sentBefore: Boolean): Result {
    val thread = state.ref.threadId
    val id = state.commandId
    val outcome: Outcome<Any> =
      when (val command = state.command) {
        ThreadCommand.Delete -> port.command(PlainRpcs.deleteThread, DeleteThread(id, thread), sentBefore)
        is ThreadCommand.Rename -> port.command(PlainRpcs.renameThread, RenameThread(id, thread, title = command.title), sentBefore)
        is ThreadCommand.RetrySetup -> port.command(PlainRpcs.retryPreparedRun, RetryPreparedRun(id, thread, command.run), sentBefore)
        is ThreadCommand.ForceStop -> port.call(PlainRpcs.forceStopThread, ForceStopThread(thread, command.run), sentBefore)
        else -> error("$command goes step by step")
      }
    return when (outcome) {
      is Outcome.Ok ->
        when (val value = outcome.value) {
          is Dispatched -> Result.Accepted(Seq(value.sequence))
          is ForceStopped -> Result.Ended(ActionPhase.Stopped(stopOutcome(value.outcome), value.sharedWithThreadIds.size))
          else -> Result.Ended(ActionPhase.Failed(ActionFailure.Unreadable, null))
        }
      is Outcome.Refused -> Result.Ended(ActionPhase.Failed(ActionFailure.Refused, outcome.message?.takeUnless { state.command is ThreadCommand.RetrySetup && state.command.run.value in it }))
      Outcome.Offline -> Result.Ended(ActionPhase.Failed(ActionFailure.Offline, null))
      Outcome.Unconfirmed -> Result.Ended(ActionPhase.Failed(ActionFailure.Unconfirmed, null))
      Outcome.NotPermitted -> Result.Ended(ActionPhase.Failed(ActionFailure.NotPermitted, null))
      is Outcome.Unreadable -> Result.Ended(ActionPhase.Failed(ActionFailure.Unreadable, null))
    }
  }

  private fun nudge(env: EnvironmentId) {
    hostOf(env)?.engine?.rowPatches { book.value.listPatches(env) }
  }

  private fun jobOf(env: EnvironmentId): Job {
    while (true) {
      val now = jobs.value
      now[env]?.let { return it }
      val created = SupervisorJob(scope.coroutineContext[Job])
      if (jobs.compareAndSet(now, now + (env to created))) return created
      created.cancel()
    }
  }

  private companion object {
    /** How long an action may be on its way before the list says that it waits. */
    const val PATIENCE_MS = 2_000L
    const val RETRY_MS = 1_000L
    const val MAX_DOUBLINGS = 5
    const val SILENT_ANSWERS = 3

    val ShellView.isCurrent: Boolean
      get() = source == ViewSource.Live && freshness == Freshness.Current && state != null

    fun archivedStamp(at: Timestamp): Stamp = Stamp(Timestamp.None, Timestamp.None, Timestamp.None, Timestamp.None, at)

    /** Whether the host has answered the ids of the action for good, or never will take it as it was. */
    val ActionFailure.wantsNewCommand: Boolean
      get() =
        when (this) {
          ActionFailure.Unconfirmed, ActionFailure.Unreadable, ActionFailure.NotSaved, ActionFailure.NotPermitted, ActionFailure.Offline -> false
          else -> true
        }

    /** Whether the command is made of [Step]s. */
    val ThreadCommand.moves: Boolean
      get() =
        when (this) {
          is ThreadCommand.Rename, ThreadCommand.Delete, is ThreadCommand.ForceStop, is ThreadCommand.RetrySetup, is ThreadCommand.Undo -> false
          else -> true
        }

    fun ActionsModel.copy(done: DoneAction?): ActionsModel = ActionsModel(actions, pending, done)

    fun ActionsModel.with(id: ActionId, change: (ActionState) -> ActionState): ActionsModel = ActionsModel(actions.map { if (it.id == id) change(it) else it }, pending, done)

    fun effectsOf(command: ThreadCommand): Effects =
      when (command) {
        ThreadCommand.Delete -> Effects(RowEffect.Hide, RowEffect.Hide)
        is ThreadCommand.Rename -> Effects(RowEffect.Title(command.title), RowEffect.Title(command.title))
        else -> Effects(null, null)
      }

    /** Whether a refusal only says that the thread is already where the action takes it. */
    fun isSoAlready(message: String?): Boolean = message != null && ("already archived" in message || "is not archived" in message)

    private val PREVIOUSLY = Regex("^Command \\S+ was previously rejected: ")

    /** The host's own words, without the ids a person cannot use. */
    fun refusalWords(message: String?, thread: ThreadId): String? = message?.replace(PREVIOUSLY, "")?.replace("Thread ${thread.value}", "This thread")?.replace("thread ${thread.value}", "this thread")

    /** Whether [now] says the setup of [run] went on, or ended again, since [before], the row when the retry was asked for. */
    fun setupOver(now: ThreadSummary?, run: RunId, before: ThreadSummary?): Boolean =
      when {
        now == null -> before != null
        now.archivedAt.isPresent || now.activeRunId != null -> true
        now.latestRunId != run -> false
        now.status != RunStatus.Failed && now.status != RunStatus.Interrupted -> true
        else -> before?.latestRunId == run && now.latestRunCompletedAt != before.latestRunCompletedAt
      }

    fun stopOutcome(outcome: ForceStopOutcome): StopOutcome =
      when (outcome) {
        ForceStopOutcome.Killed -> StopOutcome.Killed
        ForceStopOutcome.Released -> StopOutcome.Released
        ForceStopOutcome.Releasing -> StopOutcome.Releasing
        ForceStopOutcome.Shared -> StopOutcome.Shared
        ForceStopOutcome.Unknown -> StopOutcome.Other
      }
  }
}

/** [row] is the thread as the user saw it, or null after a restart, when the list brings it itself. */
internal fun effectsOf(work: Work, row: ThreadSummary?): Effects {
  val shown = row?.let { work.steps.on(it, work.at) }
  return when {
    Step.Archive in work.steps -> Effects(RowEffect.Hide, shown?.let(RowEffect::Show))
    Step.Unarchive in work.steps -> Effects(shown?.let(RowEffect::Show), RowEffect.Hide)
    else -> Effects(RowEffect.Change {
      if (work.steps.singleOrNull() is Step.Visit && work.expects.seen.isBehind(Seen.of(it, work.expects.seen.childAsk))) it else work.steps.on(it, work.at)
    }, null)
  }
}
