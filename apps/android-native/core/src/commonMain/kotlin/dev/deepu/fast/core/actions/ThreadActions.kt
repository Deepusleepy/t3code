package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.ArchiveThread
import dev.deepu.fast.core.lane.wire.DeleteThread
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.lane.wire.ForceStopOutcome
import dev.deepu.fast.core.lane.wire.ForceStopThread
import dev.deepu.fast.core.lane.wire.ForceStopped
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.RenameThread
import dev.deepu.fast.core.lane.wire.RetryPreparedRun
import dev.deepu.fast.core.lane.wire.UnarchiveThread
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.StopControl
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A change to one thread. Each has a way back: Archive and Unarchive undo each other, Rename renames again, and the UI confirms Delete first. */
sealed interface ThreadCommand {
  data object Archive : ThreadCommand

  data object Unarchive : ThreadCommand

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
)

sealed interface ActionPhase {
  /** The row already shows the result and carries a pending mark. */
  data object Sending : ActionPhase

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

/** Thread actions in flight, failed, or with a result to read. A plain success leaves the list at once. */
class ActionsModel internal constructor(val actions: List<ActionState>, internal val pending: List<Pending>) {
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
}

internal class Effects(val list: RowEffect?, val archive: RowEffect?)

internal class Pending(val action: ActionId, val env: EnvironmentId, val thread: ThreadId, val patch: RowPatch?, val archive: RowEffect?, val since: Seq)

internal interface ArchivedSink {
  val env: EnvironmentId

  fun summary(thread: ThreadId): ThreadSummary?

  fun accepted(thread: ThreadId, effect: RowEffect)
}

internal class ActionHost(val port: HostPort, val engine: EnvironmentEngine, val canForceStop: () -> Boolean)

internal class ThreadActions(
  private val scope: CoroutineScope,
  private val hostOf: (EnvironmentId) -> ActionHost?,
  private val newId: () -> String,
  private val book: MutableStateFlow<ActionsModel> = MutableStateFlow(ActionsModel(emptyList(), emptyList())),
) {
  private sealed interface Result {
    class Accepted(val sequence: Seq) : Result

    class Ended(val phase: ActionPhase) : Result
  }

  private val sinks = MutableStateFlow<List<ArchivedSink>>(emptyList())
  private val jobs = MutableStateFlow<Map<EnvironmentId, Job>>(emptyMap())

  val model: StateFlow<ActionsModel> = book.asStateFlow()

  fun perform(ref: ThreadRef, command: ThreadCommand): ActionId? {
    val host = hostOf(ref.environmentId) ?: return null
    val shell = host.engine.shell.value.state
    val live = shell?.threads?.get(ref.threadId.value)
    val archived = sinks.value.firstNotNullOfOrNull { if (it.env == ref.environmentId) it.summary(ref.threadId) else null }
    val title = (live ?: archived)?.title
    val asked =
      when (command) {
        is ThreadCommand.Rename -> command.title.trim().takeIf { it.isNotEmpty() && it != title }?.let(ThreadCommand::Rename) ?: return null
        else -> command
      }
    val state = ActionState(ActionId(newId()), ref, asked, title, ActionPhase.Sending, newId(), effectsOf(asked, live, archived))
    if (asked is ThreadCommand.ForceStop && !host.canForceStop()) {
      book.update { ActionsModel(it.actions + state.copy(phase = ActionPhase.Failed(ActionFailure.Unsupported, null)), it.pending) }
      return state.id
    }
    send(state, host)
    return state.id
  }

  fun retry(id: ActionId) {
    val state = book.value.of(id) ?: return
    val failed = state.phase as? ActionPhase.Failed ?: return
    val host = hostOf(state.ref.environmentId) ?: return
    if (state.command is ThreadCommand.ForceStop && !host.canForceStop()) return
    book.update { ActionsModel(it.actions.filter { action -> action.id != id }, it.pending) }
    val commandId = if (failed.reason == ActionFailure.Refused || state.command is ThreadCommand.RetrySetup) newId() else state.commandId
    send(state.copy(phase = ActionPhase.Sending, commandId = commandId), host, sentBefore = failed.reason == ActionFailure.Unconfirmed || failed.reason == ActionFailure.Unreadable)
  }

  fun dismiss(id: ActionId) {
    book.update { model -> if (model.of(id)?.phase == ActionPhase.Sending) model else ActionsModel(model.actions.filter { it.id != id }, model.pending) }
  }

  fun forget(env: EnvironmentId) {
    jobs.value[env]?.cancel()
    jobs.update { it - env }
    book.update { model -> ActionsModel(model.actions.filter { it.ref.environmentId != env }, model.pending.filter { it.env != env }) }
  }

  fun open(sink: ArchivedSink) = sinks.update { it + sink }

  fun close(sink: ArchivedSink) = sinks.update { it - sink }

  private fun send(state: ActionState, host: ActionHost, sentBefore: Boolean = false) {
    val env = state.ref.environmentId
    val shell = host.engine.shell.value.state
    val since = shell?.cursor ?: Seq.None
    val listed = shell?.threads?.get(state.ref.threadId.value)
    val patch = state.effects.list?.let { RowPatch(state.ref.threadId, it, null) }
    book.update { ActionsModel(it.actions + state, if (patch == null && state.effects.archive == null) it.pending else it.pending + Pending(state.id, env, state.ref.threadId, patch, state.effects.archive, since)) }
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
    book.update { model ->
      ActionsModel(
        model.actions.filter { it.id != state.id },
        model.pending.mapNotNull { if (it.action != state.id) it else it.patch?.let { patch -> Pending(it.action, env, it.thread, patch.accepted(sequence), null, it.since) } },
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
      book.update { model -> ActionsModel(model.actions, model.pending.filter { it.action != state.id }) }
      nudge(env)
    }
  }

  private fun ended(state: ActionState, phase: ActionPhase) {
    book.update { model ->
      ActionsModel(model.actions.map { if (it.id == state.id) it.copy(phase = phase) else it }, model.pending.filter { it.action != state.id })
    }
    nudge(state.ref.environmentId)
  }

  /** The thread shows how its own setup goes, so a retry that did not go through is worth a line only until the thread moves on. */
  private suspend fun leaveOnceOver(state: ActionState, run: RunId, phase: ActionPhase, host: ActionHost, listed: ThreadSummary?) {
    host.engine.shell.first { view -> book.value.of(state.id)?.phase !== phase || view.state?.let { setupOver(it.threads[state.ref.threadId.value], run, listed) } == true }
    book.update { model -> if (model.of(state.id)?.phase === phase) ActionsModel(model.actions.filter { it.id != state.id }, model.pending) else model }
  }

  private suspend fun result(state: ActionState, port: HostPort, sentBefore: Boolean): Result {
    val thread = state.ref.threadId
    val id = state.commandId
    val outcome: Outcome<Any> =
      when (val command = state.command) {
        ThreadCommand.Archive -> port.command(PlainRpcs.archiveThread, ArchiveThread(id, thread), sentBefore)
        ThreadCommand.Unarchive -> port.command(PlainRpcs.unarchiveThread, UnarchiveThread(id, thread), sentBefore)
        ThreadCommand.Delete -> port.command(PlainRpcs.deleteThread, DeleteThread(id, thread), sentBefore)
        is ThreadCommand.Rename -> port.command(PlainRpcs.renameThread, RenameThread(id, thread, title = command.title), sentBefore)
        is ThreadCommand.RetrySetup -> port.command(PlainRpcs.retryPreparedRun, RetryPreparedRun(id, thread, command.run), sentBefore)
        is ThreadCommand.ForceStop -> port.call(PlainRpcs.forceStopThread, ForceStopThread(thread, command.run), sentBefore)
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
    fun effectsOf(command: ThreadCommand, live: ThreadSummary?, archived: ThreadSummary?): Effects =
      when (command) {
        ThreadCommand.Archive -> Effects(RowEffect.Hide, live?.let(RowEffect::Show))
        ThreadCommand.Unarchive -> Effects(archived?.let(RowEffect::Show), RowEffect.Hide)
        ThreadCommand.Delete -> Effects(RowEffect.Hide, RowEffect.Hide)
        is ThreadCommand.Rename -> Effects(RowEffect.Title(command.title), RowEffect.Title(command.title))
        is ThreadCommand.ForceStop, is ThreadCommand.RetrySetup -> Effects(null, null)
      }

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
