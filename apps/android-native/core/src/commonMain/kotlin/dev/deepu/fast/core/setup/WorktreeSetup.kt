package dev.deepu.fast.core.setup

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.WorktreePhase
import dev.deepu.fast.core.lane.wire.WorktreeSetup
import dev.deepu.fast.core.lane.wire.WorktreeSetupQuery
import dev.deepu.fast.core.lane.wire.WorktreeStage
import dev.deepu.fast.core.lane.wire.WorktreeStageId
import dev.deepu.fast.core.lane.wire.WorktreeStageStatus
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.SetupStage
import dev.deepu.fast.core.wire.IsoTime
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the host last said about making a thread's worktree. [error] is the host's own words. [startedAt] is when this try began. */
data class SetupProgress(val phase: SetupPhase, val steps: List<SetupStep>, val error: String?, val startedAt: Timestamp) {
  val running: Boolean
    get() = phase == SetupPhase.Running

  val failed: Boolean
    get() = phase == SetupPhase.Failed || steps.any { it.status == StepStatus.Failed }
}

enum class SetupPhase { Running, Done, Failed, Cancelled, Unknown }

/** [name] is the setup script's own name. [percent], [detail] and [tail], the script's last output lines, are the host's. */
data class SetupStep(val kind: StepKind, val status: StepStatus, val name: String?, val percent: Int?, val detail: String?, val tail: List<String>)

enum class StepKind { CheckProject, Fetch, Checkout, Submodules, Script, Other }

enum class StepStatus { Pending, Running, Done, Skipped, Warning, Failed, Unknown }

/**
 * [progress] when it still says something about this run. While the host prepares, only a running report is about this try: an ended
 * one is from the try before it. Once the agent runs, only a script still going or one that failed is worth a card; a setup that
 * failed as a whole never got that far, so a report of one is about an earlier try.
 */
fun SetupModel.shown(progress: SetupProgress?): SetupProgress? =
  when (stage) {
    SetupStage.Preparing -> progress?.takeIf { it.running }
    SetupStage.Started -> progress?.takeIf { it.running || (it.phase == SetupPhase.Done && it.failed) }
    SetupStage.Failed, SetupStage.Stopped -> progress?.takeIf { !it.running }
  }

/**
 * Cold. Each collector subscribes on every live session until it leaves or the setup worked, so nothing is asked for while no
 * screen shows a setup. The host forgets a finished setup within a minute; its last report stays with the collector until the
 * next try begins.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun worktreeSetup(sessions: StateFlow<SessionPort?>, thread: ThreadId, setups: Flow<SetupModel?>, onUnreadable: (WireFault) -> Unit): Flow<SetupProgress?> = flow {
  coroutineScope {
    val watched = MutableStateFlow(Watched(null, null, Timestamp.None))
    launch { setups.filterNotNull().collect { setup -> watched.update { it.on(setup) } } }
    launch {
      watched
        .map { it.over }
        .distinctUntilChanged()
        .flatMapLatest { over -> if (over) emptyFlow() else sessions.flatMapLatest { it?.reports(thread, onUnreadable) ?: emptyFlow() } }
        .collect { report -> watched.update { it.hearing(report) } }
    }
    emitAll(watched.map { it.report }.distinctUntilChanged())
  }
}

/** [report] is about the try [setup] is on. A try that began by [spent] is over, and the host may still send its report again. */
private class Watched(val setup: SetupModel?, val report: SetupProgress?, val spent: Timestamp) {
  /** The host ends a setup only once its script did, so after the agent started a finished one has nothing left to say. */
  val over: Boolean
    get() = setup?.stage == SetupStage.Started && report?.phase == SetupPhase.Done

  fun on(next: SetupModel): Watched {
    val newTry = setup != null && (next.run != setup.run || (setup.stage.canRetry && next.endedAtEpochMs != setup.endedAtEpochMs))
    if (!newTry) return Watched(next, report, spent)
    val endedBy = setup?.endedAtEpochMs?.let(::Timestamp) ?: report?.takeIf { !it.running }?.startedAt ?: spent
    return Watched(next, report?.takeIf { it.startedAt > endedBy }, endedBy)
  }

  fun hearing(latest: SetupProgress?): Watched =
    when {
      latest == null -> Watched(setup, report?.takeIf { !it.running }, spent)
      latest.startedAt <= spent -> this
      else -> Watched(setup, latest, spent)
    }
}

private fun SessionPort.reports(thread: ThreadId, onUnreadable: (WireFault) -> Unit): Flow<SetupProgress?> = flow {
  val rpc = PlainRpcs.worktreeSetup
  val chunks = Channel<String>(Channel.UNLIMITED)
  val sink =
    object : StreamSink {
      override fun chunk(text: String, start: Int, end: Int) {
        chunks.trySend(text.substring(start, end))
      }

      override fun ended(end: StreamEnd) {
        chunks.close()
      }
    }
  val stream = subscribe(rpc.tag, rpc.encode(WorktreeSetupQuery(thread, includeProjectCheck = true)), sink)
  try {
    for (chunk in chunks) {
      val latest =
        try {
          latestIn(chunk)
        } catch (fault: WireFault) {
          onUnreadable(fault)
          break
        }
      emit(latest)
      stream.caughtUp()
      stream.ack()
    }
  } finally {
    stream.cancel()
  }
}

private fun latestIn(chunk: String): SetupProgress? {
  val r = JsonReader(chunk)
  var latest: WorktreeSetup? = null
  r.beginArray()
  while (r.nextElement()) latest = if (r.readNull()) null else PlainRpcs.worktreeSetup.read(r)
  return latest?.progress()
}

private fun WorktreeSetup.progress(): SetupProgress =
  SetupProgress(
    phase =
      when (phase) {
        WorktreePhase.Running -> SetupPhase.Running
        WorktreePhase.Done -> SetupPhase.Done
        WorktreePhase.Failed -> SetupPhase.Failed
        WorktreePhase.Cancelled -> SetupPhase.Cancelled
        WorktreePhase.Unknown -> SetupPhase.Unknown
      },
    steps = stages.filter { it.id != WorktreeStageId.Agent }.map { it.step(setupScript?.name) },
    error = error,
    startedAt = Timestamp(IsoTime.parse(startedAt, 0, startedAt.length)),
  )

private fun WorktreeStage.step(scriptName: String?): SetupStep =
  SetupStep(
    kind =
      when (id) {
        WorktreeStageId.CheckProject -> StepKind.CheckProject
        WorktreeStageId.Fetch -> StepKind.Fetch
        WorktreeStageId.Checkout -> StepKind.Checkout
        WorktreeStageId.Submodules -> StepKind.Submodules
        WorktreeStageId.SetupScript -> StepKind.Script
        WorktreeStageId.Agent, WorktreeStageId.Unknown -> StepKind.Other
      },
    status =
      when (status) {
        WorktreeStageStatus.Pending -> StepStatus.Pending
        WorktreeStageStatus.Running -> StepStatus.Running
        WorktreeStageStatus.Done -> StepStatus.Done
        WorktreeStageStatus.Skipped -> StepStatus.Skipped
        WorktreeStageStatus.Warning -> StepStatus.Warning
        WorktreeStageStatus.Failed -> StepStatus.Failed
        WorktreeStageStatus.Unknown -> StepStatus.Unknown
      },
    name = scriptName.takeIf { id == WorktreeStageId.SetupScript },
    percent = percent?.toInt(),
    detail = detail,
    tail = tail,
  )
