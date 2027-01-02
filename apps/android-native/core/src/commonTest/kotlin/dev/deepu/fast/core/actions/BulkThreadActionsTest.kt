package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BulkThreadActionsTest {
  private val refs = List(12) { ThreadRef(EnvironmentId("home"), ThreadId("$it")) }

  @Test fun permitsCoverTheWholeDispatchAndProgressIsExact() = runTest {
    var running = 0
    var peak = 0
    val gate = CompletableDeferred<Unit>()
    val progress = mutableListOf<BulkProgress>()
    val actions = BulkThreadActions { _, _ ->
      peak = maxOf(peak, ++running)
      gate.await()
      running--
      BulkUndo {}
    }
    val batch = async { actions.run(refs + refs, ThreadCommand.Settle, progress::add) }
    runCurrent()
    assertEquals(4, running)
    gate.complete(Unit)
    assertEquals(refs.toSet(), batch.await().succeeded)
    assertEquals(4, peak)
    assertEquals((0..refs.size).map { BulkProgress(it, refs.size) }, progress)
  }

  @Test fun cancellingWhileQueuedStopsFurtherDispatchesAndReleasesPermits() = runTest {
    val sent = mutableListOf<ThreadRef>()
    val actions = BulkThreadActions { ref, command ->
      sent += ref
      if (command == ThreadCommand.Archive) awaitCancellation()
      BulkUndo {}
    }
    val batch = launch { actions.run(refs, ThreadCommand.Archive) }
    runCurrent()
    batch.cancelAndJoin()
    assertEquals(refs.take(4), sent)
    assertEquals(refs.size, actions.run(refs, ThreadCommand.Pin).succeeded.size)
  }

  @Test fun retryAndUndoOnlyTouchTheirOwnFailuresAndKeepPriorSuccesses() = runTest {
    val attempts = mutableListOf<ThreadRef>()
    val undone = mutableListOf<ThreadRef>()
    val failures = refs.takeLast(2)
    val actions = BulkThreadActions { ref, _ ->
      val first = ref !in attempts
      attempts += ref
      if (first && ref in failures) error("Offline")
      BulkUndo {
        undone += ref
        if (ref == refs.first() && undone.size == 1) error("Busy")
      }
    }
    val result = actions.run(refs, ThreadCommand.Snooze(1234))
    assertEquals(refs.dropLast(2).toSet(), result.succeeded)
    assertEquals(failures.toSet(), result.failed.keys)
    val retried = actions.retryFailed(result)
    assertEquals(refs + failures, attempts)
    assertEquals(refs.toSet(), retried.succeeded)
    val undo = actions.undo(retried)
    assertEquals(setOf(refs.first()), undo.failed.keys)
    assertFalse(undo.canUndo)
    assertEquals(refs.toSet(), actions.retryFailed(undo).succeeded)
    assertEquals(refs + refs.first(), undone)
  }

  @Test fun stoppingTheBatchPreservesUndoForActionsAlreadyDispatched() = runTest {
    val gate = CompletableDeferred<Unit>()
    val undone = mutableSetOf<ThreadRef>()
    val actions = BulkThreadActions { ref, _ ->
      gate.await()
      BulkUndo { undone += ref }
    }
    val batch = async { actions.run(refs, ThreadCommand.Archive) }
    runCurrent()
    actions.stopPending()
    gate.complete(Unit)
    val result = batch.await()
    assertEquals(refs.take(4).toSet(), result.succeeded)
    assertEquals(refs.drop(4).toSet(), result.failed.keys)
    actions.undo(result)
    assertEquals(result.succeeded, undone)
  }

  @Test fun partialUndoSkipsRejectedThreads() = runTest {
    val undone = mutableListOf<ThreadRef>()
    val actions = BulkThreadActions { ref, _ ->
      if (ref != refs.last()) error("Denied")
      BulkUndo { undone += ref }
    }
    actions.undo(actions.run(refs, ThreadCommand.MarkUnread))
    assertEquals(listOf(refs.last()), undone)
  }
}
