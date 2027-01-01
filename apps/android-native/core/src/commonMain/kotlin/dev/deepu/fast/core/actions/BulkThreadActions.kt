package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.*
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
  internal val undoing: Map<ThreadRef, BulkUndo?>? = null,
) {
  val succeeded get() = completed.keys
  val isUndo get() = undoing != null
  val canUndo get() = !isUndo && completed.values.any { it != null }
}

class BulkThreadActions private constructor(
  private val core: T3Core?,
  private val dispatch: suspend (ThreadRef, ThreadCommand) -> BulkUndo,
) {
  constructor(dispatch: suspend (ThreadRef, ThreadCommand) -> BulkUndo) : this(null, dispatch)
  constructor(core: T3Core) : this(core, core::dispatchBulk)

  private val permits = Semaphore(4)

  suspend fun run(
    threads: Collection<ThreadRef>, command: ThreadCommand, progress: (BulkProgress) -> Unit = {},
  ): BulkResult {
    require(command == ThreadCommand.Settle || command is ThreadCommand.Snooze || command == ThreadCommand.Archive ||
      command == ThreadCommand.Pin || command == ThreadCommand.Unpin || command == ThreadCommand.MarkUnread)
    return execute(threads.toSet(), command, emptyMap(), null, progress)
  }

  suspend fun retryFailed(result: BulkResult, progress: (BulkProgress) -> Unit = {}) =
    execute(result.failed.keys, result.command, result.completed, result.undoing, progress)

  suspend fun undo(result: BulkResult, progress: (BulkProgress) -> Unit = {}): BulkResult {
    require(result.canUndo)
    return execute(result.succeeded, result.command, emptyMap(), result.completed, progress)
  }

  private suspend fun execute(
    refs: Set<ThreadRef>, command: ThreadCommand, prior: Map<ThreadRef, BulkUndo?>,
    undoing: Map<ThreadRef, BulkUndo?>?, progress: (BulkProgress) -> Unit,
  ): BulkResult = coroutineScope {
    val completed = prior.toMutableMap()
    val failed = mutableMapOf<ThreadRef, Exception>()
    val archives = mutableMapOf<EnvironmentId, ArchivedHandle>()
    val lock = Mutex()
    progress(BulkProgress(0, refs.size))
    try {
      refs.map { ref ->
        async {
          permits.withPermit {
            ensureActive()
            var failure: Exception? = null
            val undo = try {
              if (undoing == null) dispatch(ref, command)
              else {
                if (core != null && command == ThreadCommand.Archive) {
                  val archive = lock.withLock { archives.getOrPut(ref.environmentId) { core.archived(ref.environmentId) } }
                  check(archive.model.first { it.state != ArchivedState.Loading }.state == ArchivedState.Ready)
                }
                ensureActive()
                checkNotNull(undoing[ref]).undo()
                null
              }
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (error: Exception) {
              failure = error
              null
            }
            lock.withLock {
              if (failure == null) completed[ref] = undo else failed[ref] = failure
              progress(BulkProgress(completed.size - prior.size + failed.size, refs.size))
            }
          }
        }
      }.awaitAll()
      BulkResult(command, completed, failed, undoing)
    } finally {
      archives.values.forEach { it.close() }
    }
  }
}

private suspend fun T3Core.sendBulk(ref: ThreadRef, command: ThreadCommand, before: ThreadChoices?) {
  currentCoroutineContext().ensureActive()
  val id = checkNotNull(perform(ref, command, before)) { "Thread unavailable or already changed" }
  val result = actions.first { it.of(id)?.isUnderWay != true }.of(id)
  dismissAction(id)
  if (result?.phase is ActionPhase.Failed) {
    error(result.phase.message ?: result.phase.reason.name)
  }
}

private suspend fun T3Core.dispatchBulk(ref: ThreadRef, command: ThreadCommand): BulkUndo {
  val before = checkNotNull(choices(ref))
  val row = before.row
  val restore = buildList {
    when (command) {
      ThreadCommand.Archive -> add(ThreadCommand.Unarchive)
      ThreadCommand.Settle -> {
        add(ThreadCommand.Unsettle)
        if (row.pinnedAt.isPresent) add(ThreadCommand.Pin)
      }
      ThreadCommand.Pin -> add(if (ThreadListPresenter.isSettled(row)) ThreadCommand.Settle else ThreadCommand.Unpin)
      ThreadCommand.Unpin -> add(ThreadCommand.Pin)
      is ThreadCommand.Snooze -> if (!row.snoozedUntil.isPresent) add(ThreadCommand.Wake)
      ThreadCommand.MarkUnread -> add(ThreadCommand.MarkSeen(checkNotNull(ThreadListPresenter.resultOf(Step.MarkUnread.on(row, row.updatedAt)))))
      else -> error("Unsupported bulk action")
    }
    if (row.snoozedUntil.isPresent && (command is ThreadCommand.Snooze || command == ThreadCommand.Pin || command == ThreadCommand.Settle)) {
      add(ThreadCommand.Snooze(row.snoozedUntil.epochMs))
    }
  }
  sendBulk(ref, command, before)
  var next = 0
  return BulkUndo {
    while (next < restore.size) {
      val inverse = restore[next]
      val current = if (inverse == ThreadCommand.Unarchive) null else checkNotNull(choices(ref))
      if (next == 0 && current != null) {
        check(!before.seen.isBehind(current.seen))
        if (command is ThreadCommand.Snooze) check(current.row.snoozedUntil.epochMs == command.untilEpochMs)
      }
      sendBulk(ref, inverse, current)
      next++
    }
  }
}
