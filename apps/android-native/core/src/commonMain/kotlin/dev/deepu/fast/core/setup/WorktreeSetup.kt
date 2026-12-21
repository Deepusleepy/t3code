package dev.deepu.fast.core.setup

import dev.deepu.fast.core.ThreadId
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
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.scan

/** What the host last said about making a thread's worktree. [error] is the host's own words. */
data class SetupProgress(val running: Boolean, val failed: Boolean, val steps: List<SetupStep>, val error: String?)

/** [name] is the setup script's own name. [percent], [detail] and [tail], the script's last output lines, are the host's. */
data class SetupStep(val kind: StepKind, val status: StepStatus, val name: String?, val percent: Int?, val detail: String?, val tail: List<String>)

enum class StepKind { CheckProject, Fetch, Checkout, Submodules, Script, Other }

enum class StepStatus { Pending, Running, Done, Skipped, Warning, Failed, Unknown }

/**
 * [progress] when it still says something about this run. While the host prepares, only a running report is about this try: an ended
 * one is from the try before it. Once the agent runs, only a script still going or one that failed is worth a card.
 */
fun SetupModel.shown(progress: SetupProgress?): SetupProgress? =
  when (stage) {
    SetupStage.Preparing -> progress?.takeIf { it.running }
    SetupStage.Started -> progress?.takeIf { it.running || it.failed }
    SetupStage.Failed, SetupStage.Stopped -> progress?.takeIf { !it.running }
  }

/**
 * Cold. Each collector subscribes on every live session until it leaves, so nothing is asked for while no screen shows a setup.
 * The host forgets a finished setup within a minute; the last finished report stays with the collector.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun worktreeSetup(sessions: StateFlow<SessionPort?>, thread: ThreadId, onUnreadable: (WireFault) -> Unit): Flow<SetupProgress?> =
  sessions
    .flatMapLatest { session -> if (session == null) emptyFlow() else session.reports(thread, onUnreadable) }
    .scan<SetupProgress?, SetupProgress?>(null) { held, latest -> latest ?: held?.takeIf { !it.running } }
    .distinctUntilChanged()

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
    running = phase == WorktreePhase.Running,
    failed = phase == WorktreePhase.Failed || stages.any { it.status == WorktreeStageStatus.Failed },
    steps = stages.filter { it.id != WorktreeStageId.Agent }.map { it.step(setupScript?.name) },
    error = error,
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
