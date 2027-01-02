package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.ArchivedQuery
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

fun interface BulkUndo {
  suspend fun undo()
}

data class BulkProgress(val completed: Int, val total: Int)

class BulkResult internal constructor(
  val command: ThreadCommand,
  internal val completed: Map<ThreadRef, BulkUndo?>,
  val failed: Map<ThreadRef, Exception>,
  val queued: Set<ThreadRef>,
  internal val undoing: Map<ThreadRef, BulkUndo?>?,
) {
  val succeeded get() = completed.keys
  val isUndo get() = undoing != null
  val canUndo get() = !isUndo && completed.values.any { it != null }
}

class BulkThreadActions private constructor(
  private val core: T3Core?,
  private val dispatch: suspend (ThreadRef, ThreadCommand) -> BulkUndo?,
) {
  constructor(dispatch: suspend (ThreadRef, ThreadCommand) -> BulkUndo) : this(null, dispatch)
  constructor(core: T3Core) : this(core, { ref, command -> core.dispatchBulk(ref, command, null) })

  private val permits = Semaphore(4)
  private val cancellation = MutableStateFlow(Any())

  fun stopPending() {
    cancellation.value = Any()
  }

  suspend fun run(
    threads: Collection<ThreadRef>, command: ThreadCommand, progress: (BulkProgress) -> Unit = {},
  ): BulkResult {
    require(command == ThreadCommand.Settle || command is ThreadCommand.Snooze || command == ThreadCommand.Archive ||
      command == ThreadCommand.Pin || command == ThreadCommand.Unpin || command == ThreadCommand.MarkUnread)
    return execute(threads.toSet(), command, null, null, progress)
  }

  suspend fun retryFailed(result: BulkResult, progress: (BulkProgress) -> Unit = {}) =
    execute(result.failed.keys, result.command, result, result.undoing, progress)

  suspend fun undo(result: BulkResult, progress: (BulkProgress) -> Unit = {}): BulkResult {
    require(result.canUndo)
    val targets = result.completed.filterValues { it != null }
    return execute(targets.keys, result.command, null, targets, progress)
  }

  private suspend fun execute(
    refs: Set<ThreadRef>, command: ThreadCommand, prior: BulkResult?,
    undoing: Map<ThreadRef, BulkUndo?>?, progress: (BulkProgress) -> Unit,
  ): BulkResult {
    val generation = cancellation.value
    val completed = prior?.completed.orEmpty().toMutableMap()
    val queued = prior?.queued.orEmpty().toMutableSet()
    val failed = mutableMapOf<ThreadRef, Exception>()
    val archives = mutableMapOf<EnvironmentId, ArchivedHandle>()
    val lock = Mutex()
    var finished = 0
    progress(BulkProgress(0, refs.size))
    try {
      coroutineScope {
        val batch = coroutineContext
        for (ref in refs) launch {
          permits.withPermit {
            batch.ensureActive()
            val retry = prior?.failed?.get(ref) as? FailedAction
            var failure: Exception? = null
            val undo = try {
              when {
                cancellation.value !== generation -> throw IllegalStateException("Cancelled before dispatch")
                undoing != null -> {
                  val action = checkNotNull(undoing[ref])
                  if (core != null && command == ThreadCommand.Archive) {
                    check(core.shell(ref.environmentId)?.value?.confirmedSession != null)
                    val archive = lock.withLock { archives.getOrPut(ref.environmentId) { core.archived(ref.environmentId) } }
                    val state = withTimeoutOrNull(5_000) { archive.model.first { it.state != ArchivedState.Loading } }
                    check(state?.state == ArchivedState.Ready)
                    (action as CoreUndo).checkArchive(archive)
                  }
                  batch.ensureActive()
                  check(cancellation.value === generation)
                  action.undo()
                  null
                }
                retry != null -> checkNotNull(core).dispatchBulk(ref, command, retry)
                else -> dispatch(ref, command)
              }
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (error: Exception) {
              failure = error
              null
            }
            lock.withLock {
              when (failure) {
                null -> completed[ref] = undo
                is QueuedAction -> queued.add(ref)
                else -> failed[ref] = failure
              }
              progress(BulkProgress(++finished, refs.size))
            }
          }
        }
      }
      return BulkResult(command, completed, failed, queued, undoing)
    } finally {
      archives.values.forEach { it.close() }
    }
  }
}

private class QueuedAction : Exception()

private class FailedAction(val id: ActionId, val before: ThreadChoices?, phase: ActionPhase.Failed) :
  Exception(phase.message ?: phase.reason.name)

private fun T3Core.retryBulk(failure: FailedAction): ActionId {
  val previous = actions.value
  val failed = previous.of(failure.id)?.takeIf { it.phase is ActionPhase.Failed } ?: throw failure
  retryAction(failed.id)
  val next = actions.value
  return next.of(failed.id)?.id ?: next.actions.lastOrNull {
    it.ref == failed.ref && it.command == failed.command && previous.of(it.id) == null
  }?.id ?: next.done?.takeIf { it.ref == failed.ref && it.command == failed.command && it !== previous.done }?.id ?: throw failure
}

private suspend fun T3Core.awaitBulk(id: ActionId, before: ThreadChoices?) {
  val phase = actions.first { it.of(id)?.phase != ActionPhase.Sending }.of(id)?.phase
  if (phase == ActionPhase.Waiting) throw QueuedAction()
  if (phase is ActionPhase.Failed) throw FailedAction(id, before, phase)
  if (withTimeoutOrNull(5_000) { actions.first { model -> model.pending.none { it.action == id } } } == null) {
    throw QueuedAction()
  }
}

private suspend fun T3Core.dispatchBulk(ref: ThreadRef, command: ThreadCommand, retry: FailedAction?): BulkUndo? {
  currentCoroutineContext().ensureActive()
  val before = checkNotNull(retry?.before ?: choices(ref))
  val id = if (retry == null) checkNotNull(perform(ref, command, before)) else retryBulk(retry)
  val work = actions.value.of(id)?.work
  awaitBulk(id, before)
  val row = before.row
  val after = if (command == ThreadCommand.Archive) {
    val registry = runtime as Registry
    val stamp = registry.engines.find { it.owner.env == ref.environmentId }?.archivedAt(ref.threadId)
      ?: withTimeoutOrNull(5_000) {
        val result = registry.port(ref.environmentId)?.call(archivedShell, ArchivedQuery(compactShell = true, compactIds = true))
        (result as? Outcome.Ok)?.value?.threads?.get(ref.threadId.value)?.archivedAt?.takeIf { it.isPresent }
      }
    row.copy(archivedAt = checkNotNull(stamp))
  } else checkNotNull(shell(ref.environmentId)?.value?.state?.threads?.get(ref.threadId.value))
  val expected = work?.steps?.on(row, work.at) ?: when (command) {
    ThreadCommand.Archive -> Step.Archive
    ThreadCommand.Settle -> Step.Settle()
    is ThreadCommand.Snooze -> Step.Snooze(Timestamp(command.untilEpochMs))
    ThreadCommand.Pin -> Step.Pin(null)
    ThreadCommand.Unpin -> Step.Unpin
    ThreadCommand.MarkUnread -> Step.MarkUnread
    else -> error("Unsupported bulk action")
  }.on(row, after.updatedAt)
  check(Placement.of(after) == Placement.of(expected) && after.lastVisitedAt == expected.lastVisitedAt)
  return CoreUndo(this, DoneAction(id, ref, command, row.title, row, after, before.seen, Stamp.of(after)))
}

private class CoreUndo(private val core: T3Core, private val done: DoneAction) : BulkUndo {
  private val ref = done.ref
  private val after = checkNotNull(done.after)
  private var retry: FailedAction? = null

  fun checkArchive(handle: ArchivedHandle) {
    val archived = (handle as? ArchivedSink)?.summary(ref.threadId)
    check(archived != null && archived.archivedAt == after.archivedAt)
  }

  @OptIn(ExperimentalTime::class)
  override suspend fun undo() {
    currentCoroutineContext().ensureActive()
    val at = Timestamp(Clock.System.now().toEpochMilliseconds())
    val steps = stepsBack(checkNotNull(done.before), after, at)
    if (steps.isEmpty()) return
    check(core.shell(ref.environmentId)?.value?.confirmedSession != null)
    val current = if (after.archivedAt.isPresent) null else checkNotNull(core.choices(ref))
    if (current != null) {
      val seen = checkNotNull(done.seen)
      val expects = Expects.of(after, seen, steps, at).copy(stamp = done.stamp)
      check(expects.standing(current.row, current.seen.childAsk, steps, false, at.epochMs) == Standing.Fits)
      check(!seen.isBehind(current.seen) && after.lastVisitedAt == current.row.lastVisitedAt)
    }
    val action = retry?.let { core.retryBulk(it) } ?: checkNotNull((core.runtime as Registry).undoBulk(done))
    try {
      core.awaitBulk(action, current)
      retry = null
    } catch (error: FailedAction) {
      retry = error
      throw error
    }
  }
}
