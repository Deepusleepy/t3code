package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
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
import dev.deepu.fast.core.lane.wire.DeleteThread
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.lane.wire.ForceStopOutcome
import dev.deepu.fast.core.lane.wire.ForceStopThread
import dev.deepu.fast.core.lane.wire.ForceStopped
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.RenameThread
import dev.deepu.fast.core.lane.wire.RetryPreparedRun
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.over
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineScope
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

  /** The thread waits for an answer from the user. The row never moved. */
  AsksYou,

  /** A message to the thread has not left this device yet. The row never moved. */
  Unsent,

  /** The snooze would end in the past. */
  TimePassed,

  /** The thread changed on the host before this could go, so it was left as it is there. */
  MovedOn,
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
data class DoneAction internal constructor(val id: ActionId, val ref: ThreadRef, val command: ThreadCommand, val title: String?, internal val before: ThreadSummary?, internal val after: ThreadSummary?) {
  val canUndo: Boolean
    get() = before != null
}

/**
 * What the user can do with a thread now. [lead] is the one action a swipe gives: Settle, Unsettle or Wake. A block says why
 * the host would refuse; performing it anyway fails at once with that reason and moves nothing.
 */
@ConsistentCopyVisibility
data class ThreadChoices internal constructor(
  val title: String,
  val lead: ThreadCommand,
  val leadBlock: ActionFailure?,
  val snooze: Boolean,
  val snoozeBlock: ActionFailure?,
  val pin: ThreadCommand,
  val markUnread: Boolean,
  val archiveBlock: ActionFailure?,
)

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

/** Where actions under way are kept until they end, in the order they were made. Neither call waits. */
internal interface ActionShelf {
  fun keep(action: ActionState)

  fun drop(id: ActionId)
}

internal class ActionHost(val port: HostPort, val engine: EnvironmentEngine, val canForceStop: () -> Boolean)

internal class ThreadActions(
  private val scope: CoroutineScope,
  private val hostOf: (EnvironmentId) -> ActionHost?,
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

  private val sinks = MutableStateFlow<List<ArchivedSink>>(emptyList())
  private val jobs = MutableStateFlow<Map<EnvironmentId, Job>>(emptyMap())

  val model: StateFlow<ActionsModel> = book.asStateFlow()

  fun choices(ref: ThreadRef): ThreadChoices? {
    val host = hostOf(ref.environmentId) ?: return null
    val row = listed(ref, host) ?: return null
    val now = nowMs()
    val unsent = ref.threadId.value in host.engine.hostThreads.unsent
    val snoozed = ThreadListPresenter.isSnoozed(row, now, host.engine.hostThreads.childAsks().of(ref.threadId))
    val settled = ThreadListPresenter.isSettled(row)
    val lead = if (snoozed) ThreadCommand.Wake else if (settled) ThreadCommand.Unsettle else ThreadCommand.Settle
    return ThreadChoices(
      title = row.title,
      lead = lead,
      leadBlock = if (lead == ThreadCommand.Settle) obstacle(Step.Settle(null), row, unsent, now) else null,
      snooze = !settled || snoozed,
      snoozeBlock = obstacle(Step.Snooze(Timestamp(Long.MAX_VALUE)), row, unsent, now),
      pin = if (row.pinnedAt.isPresent) ThreadCommand.Unpin else ThreadCommand.Pin,
      markUnread = canBeUnread(row),
      archiveBlock = obstacle(Step.Archive, row, unsent, now),
    )
  }

  fun perform(ref: ThreadRef, command: ThreadCommand): ActionId? {
    val host = hostOf(ref.environmentId) ?: return null
    val live = listed(ref, host)
    val archived = sinks.value.firstNotNullOfOrNull { if (it.env == ref.environmentId) it.summary(ref.threadId) else null }
    val row = if (command == ThreadCommand.Unarchive) archived ?: live else live ?: archived
    if (command.moves) return move(ref, command, stepsFor(command, row ?: return null) ?: return null, row, host, undoes = null)
    val title = row?.title
    val asked =
      when (command) {
        is ThreadCommand.Rename -> command.title.trim().takeIf { it.isNotEmpty() && it != title }?.let(ThreadCommand::Rename) ?: return null
        else -> command
      }
    val state = ActionState(ActionId(newId()), ref, asked, title, ActionPhase.Sending, newId(), effectsOf(asked))
    if (asked is ThreadCommand.ForceStop && !host.canForceStop()) {
      book.update { ActionsModel(it.actions + state.copy(phase = ActionPhase.Failed(ActionFailure.Unsupported, null)), it.pending, it.done) }
      return state.id
    }
    send(state, host)
    return state.id
  }

  /** Takes back [id], the newest [DoneAction]. One that never left is simply gone. */
  fun undo(id: ActionId): ActionId? {
    val done = book.value.done?.takeIf { it.id == id && it.canUndo } ?: return null
    val host = hostOf(done.ref.environmentId) ?: return null
    var called = false
    book.update { model ->
      val state = model.of(id)
      called = state != null && state.isUnderWay && !state.begun
      if (called) model.without(id).copy(done = null) else model.copy(done = null)
    }
    if (called) {
      shelf.drop(id)
      nudge(done.ref.environmentId)
      return null
    }
    val after = done.after!!
    val steps = stepsBack(done.before!!, after, Timestamp(nowMs()))
    if (steps.isEmpty()) return null
    return move(done.ref, ThreadCommand.Undo(done.command), steps, after, host, undoes = id)
  }

  fun retry(id: ActionId) {
    val state = book.value.of(id) ?: return
    val failed = state.phase as? ActionPhase.Failed ?: return
    val host = hostOf(state.ref.environmentId) ?: return
    if (state.command is ThreadCommand.ForceStop && !host.canForceStop()) return
    book.update { it.without(id) }
    val work = state.work
    if (work != null) {
      val row = listed(state.ref, host)
      if (state.command is ThreadCommand.Undo) row?.let { move(state.ref, state.command, work.steps, it, host, undoes = null) } else perform(state.ref, state.command)
      return
    }
    val commandId = if (failed.reason == ActionFailure.Refused || state.command is ThreadCommand.RetrySetup) newId() else state.commandId
    send(state.copy(phase = ActionPhase.Sending, commandId = commandId), host, sentBefore = failed.reason == ActionFailure.Unconfirmed || failed.reason == ActionFailure.Unreadable)
  }

  fun dismiss(id: ActionId) {
    book.update { model ->
      val rest = if (model.of(id)?.isUnderWay == false) model.without(id) else model
      if (rest.done?.id == id) rest.copy(done = null) else rest
    }
  }

  fun forget(env: EnvironmentId) {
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
    for (state in book.value.actions) if (state.ref.environmentId == env && state.work != null && state.isUnderWay) scope.launch(jobOf(env)) { deliver(state, state.work) }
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

  private fun stepsFor(command: ThreadCommand, row: ThreadSummary): List<Step>? {
    val archived = row.archivedAt.isPresent
    val step =
      when (command) {
        ThreadCommand.Settle -> Step.Settle(row.latestRunId).takeUnless { ThreadListPresenter.isSettled(row) }
        ThreadCommand.Unsettle -> Step.Unsettle().takeIf { ThreadListPresenter.isSettled(row) }
        is ThreadCommand.Snooze -> Step.Snooze(Timestamp(command.untilEpochMs))
        ThreadCommand.Wake -> Step.Wake.takeIf { row.snoozedUntil.isPresent }
        ThreadCommand.Pin -> if (row.pinnedAt.isPresent) null else Step.Pin(keyAbove(firstPinKey()))
        ThreadCommand.Unpin -> Step.Unpin.takeIf { row.pinnedAt.isPresent }
        ThreadCommand.MarkUnread -> Step.MarkUnread.takeIf { canBeUnread(row) }
        ThreadCommand.Archive -> return if (archived) null else listOf(Step.Archive)
        ThreadCommand.Unarchive -> return if (archived) listOf(Step.Unarchive) else null
        else -> null
      }
    return step?.takeUnless { archived }?.let(::listOf)
  }

  private fun move(ref: ThreadRef, command: ThreadCommand, steps: List<Step>, row: ThreadSummary, host: ActionHost, undoes: ActionId?): ActionId {
    val env = ref.environmentId
    val now = nowMs()
    val at = Timestamp(now)
    val id = ActionId(newId())
    val work = Work(steps, steps.map { newId() }, at, Expects.of(row, steps, at), undoes)
    val state = ActionState(id, ref, command, row.title, ActionPhase.Sending, work.ids.first(), effectsOf(work, row), work)
    val unsent = ref.threadId.value in host.engine.hostThreads.unsent
    val blocked = if (host.engine.link.value == LinkState.Unauthorized) ActionFailure.NotPermitted else steps.firstNotNullOfOrNull { obstacle(it, row, unsent, now) }
    if (blocked != null) {
      book.update { model -> ActionsModel(model.actions.filterNot { it.ref == ref && it.command == command && !it.isUnderWay } + state.copy(phase = ActionPhase.Failed(blocked, null)), model.pending) }
      return id
    }
    val done = if (command is ThreadCommand.Undo) null else DoneAction(id, ref, command, row.title, row, steps.on(row, at))
    shelf.keep(state)
    val since = host.engine.shell.value.state?.cursor ?: Seq.None
    book.update { ActionsModel(it.actions + state, it.pending + pendingOf(state, since), done) }
    if (Step.MarkUnread in steps) host.engine.leaveUnread(ref.threadId)
    nudge(env)
    scope.launch(jobOf(env)) { deliver(state, work) }
    return id
  }

  /** Takes one action to its host, however long that needs. It ends only when the host has it, refuses it, or no longer has the thread the user acted on. */
  private suspend fun deliver(state: ActionState, work: Work) = coroutineScope {
    val host = hostOf(state.ref.environmentId) ?: return@coroutineScope
    val patience = launch {
      withTimeoutOrNull(PATIENCE_MS) { host.engine.link.first { it is LinkState.Offline || it == LinkState.Unauthorized } }
      waiting(state)
    }
    book.first { model -> model.actions.takeWhile { it.id != state.id }.none { it.ref == state.ref && it.work != null && it.isUnderWay } }
    if (book.value.of(state.id) == null) return@coroutineScope patience.cancel()
    val since = host.engine.shell.value.state?.cursor ?: Seq.None
    val result = settled(state, work, host)
    patience.cancel()
    when (result) {
      null -> gone(state)
      is Result.Accepted -> accepted(state, host, result.sequence, since)
      is Result.Ended -> ended(state, result.phase)
    }
  }

  /** How [work] ended on the host, or null when there is nothing left to do or to say. */
  private suspend fun settled(state: ActionState, work: Work, host: ActionHost): Result? {
    val id = state.ref.threadId
    var silent = 0
    var tries = 0
    while (true) {
      val session = host.port.nextSession(after = null) {}
      val threads = host.engine.shell.first { it.isCurrent }.state!!.threads
      if (host.port.sessions.value !== session) continue
      val landed = book.value.pending.mapNotNull { pending -> pending.patch?.takeIf { it.accepted && it.thread == id && pending.env == state.ref.environmentId } }
      val row = landed.over(threads[id.value])
      if (row != null) {
        if (Step.Unarchive in work.steps && !row.archivedAt.isPresent && work.steps.size == 1) return Result.Accepted(Seq.None)
        if (Step.Unarchive !in work.steps && !work.expects.hold(row, work.steps, nowMs())) return Result.Ended(ActionPhase.Failed(ActionFailure.MovedOn, null))
      }
      if (!begin(state)) return null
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

  private suspend fun send(work: Work, port: HostPort, session: SessionPort, thread: ThreadId): Outcome<Dispatched> {
    var last: Outcome<Dispatched> = Outcome.Offline
    for ((index, step) in work.steps.withIndex()) {
      last = step.send(port, session, thread, work.ids[index], sentBefore = true)
      if (last !is Outcome.Ok) break
    }
    return last
  }

  /** False when the user called the action off before anything left. */
  private fun begin(state: ActionState): Boolean {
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

  private fun gone(state: ActionState) {
    shelf.drop(state.id)
    book.update { it.without(state.id) }
    nudge(state.ref.environmentId)
  }

  private fun send(state: ActionState, host: ActionHost, sentBefore: Boolean = false) {
    val env = state.ref.environmentId
    val shell = host.engine.shell.value.state
    val since = shell?.cursor ?: Seq.None
    val listed = shell?.threads?.get(state.ref.threadId.value)
    val pending = pendingOf(state, since)
    book.update { ActionsModel(it.actions + state, if (pending.patch == null && pending.archive == null) it.pending else it.pending + pending, it.done) }
    nudge(env)
    scope.launch(jobOf(env)) {
      when (val result = result(state, host.port, sentBefore)) {
        is Result.Accepted -> accepted(state, host, result.sequence, since)
        is Result.Ended -> {
          ended(state, result.phase)
          if (state.command is ThreadCommand.RetrySetup) leaveOnceOver(state, state.command.run, result.phase, host, listed)
        }
      }
    }
  }

  private fun accepted(state: ActionState, host: ActionHost, sequence: Seq, since: Seq) {
    val env = state.ref.environmentId
    if (state.work != null) shelf.drop(state.id)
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
      book.update { model -> ActionsModel(model.actions, model.pending.filter { it.action != state.id }, model.done) }
      nudge(env)
    }
  }

  /** The row goes back to what the host has. An action the user already took back ends without a word, and so does its undo. */
  private fun ended(state: ActionState, phase: ActionPhase) {
    var over: List<ActionId> = emptyList()
    book.update { model ->
      val undo = model.actions.firstOrNull { it.work?.undoes == state.id }
      over = listOfNotNull(state.id.takeIf { state.work != null }, undo?.id)
      val rest = if (undo != null) model.without(undo.id).without(state.id) else ActionsModel(model.actions, model.pending.filter { it.action != state.id }, model.done).with(state.id) { it.copy(phase = phase) }
      if (rest.done?.id == state.id) rest.copy(done = null) else rest
    }
    over.forEach(shelf::drop)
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
    else -> Effects(RowEffect.Change { work.steps.on(it, work.at) }, null)
  }
}
