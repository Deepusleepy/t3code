package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.UserStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One environment's outbox. Messages are durable: each is stored with its exact payload before its
 * first send, sent in order per thread one at a time, and resent with the same command id while the
 * outcome is unknown, up to a budget counted before each send. A send proven never to have left
 * gives its attempt back. Controls (stop and decisions) skip that order and go out only at the
 * moment the user acts on a live session; nothing ever sends one later on its own. All state is
 * confined to one coroutine; network calls run beside it and report back, so nothing waits on the
 * network while holding state. A failure inside that coroutine goes to onError and never stops it.
 * What it keeps in memory about operations that need nothing more is capped; the oldest go first.
 */
@OptIn(ExperimentalUuidApi::class)
class Outbox
private constructor(
  private val env: EnvironmentId,
  private val store: UserStore,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val newId: () -> String,
  private val maxAttempts: Int,
  private val onError: (Throwable) -> Unit,
  private val guard: DispatchGuard,
  private var gen: Long,
  stored: List<StoredOperation>,
) {
  companion object {
    /** Loads the environment's stored operations before the outbox exists, so no call can see it half loaded. */
    suspend fun open(
      env: EnvironmentId,
      store: UserStore,
      scope: CoroutineScope,
      nowMs: () -> Long,
      onError: (Throwable) -> Unit,
      newId: () -> String = { Uuid.random().toString() },
      maxAttempts: Int = 3,
      guard: DispatchGuard = DispatchGuard { _, _ -> TargetRun.Unknown },
    ): Outbox = Outbox(env, store, scope, nowMs, newId, maxAttempts, onError, guard, store.registration(env)?.owner?.gen ?: 0L, store.operations(env))

    /** The local refusal of a message whose target run ended while it waited. */
    const val TARGET_RUN_ENDED = "TargetRunEnded"
    private const val MAX_SETTLED = 64
  }

  private sealed class Op(val id: OperationId, val thread: ThreadId, var commandId: String, var payload: String, var phase: ReceiptStatus.Progress) {
    abstract val kind: OperationKind
    var dispatch = 0L
  }

  private class Message(row: StoredOperation, override val kind: OperationKind.Message) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
    var gen = row.gen
    val target = CommandWire.targetRun(row.payload)
    var order = row.order
    var attempts = row.attempts
    val unresolvedSends = HashSet<Long>(4)
    var refunds = 0

    fun resetAttempts() {
      attempts = 0
      unresolvedSends.clear()
      refunds = 0
    }
  }

  private class LiveControl(id: OperationId, thread: ThreadId, commandId: String, payload: String) : Op(id, thread, commandId, payload, ReceiptStatus.NotSent) {
    override val kind = OperationKind.Control
  }

  private class ImportedControl(row: StoredOperation) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
    override val kind = OperationKind.Control
    var confirmed = false
  }

  private class Task(val run: suspend () -> Unit, val caller: CompletableDeferred<*>?)

  private val inbox = Channel<Task>(Channel.UNLIMITED)
  private val ops = LinkedHashMap<OperationId, Op>()
  private val _receipts = MutableStateFlow<Map<OperationId, Receipt>>(emptyMap())
  val receipts: StateFlow<Map<OperationId, Receipt>> = _receipts.asStateFlow()
  private var port: CommandPort? = null
  private var dispatches = 0L
  private var refundsDue = false
  private val supervisor = SupervisorJob(scope.coroutineContext[Job])
  private val sends = SupervisorJob(supervisor)
  private val sendScope = CoroutineScope(scope.coroutineContext + sends)

  init {
    for (row in stored) ops[row.id] = restore(row)
    publish()
  }

  private val actor = scope.launch(supervisor) { runActor() }

  /** Stores the message and, when its thread is free on a live session, records its first attempt in the same commit and sends it. */
  suspend fun send(command: MessageCommand, draftRevision: Long): SubmitResult =
    onActor {
      val commandId = newId()
      val messageId = newId()
      val payload = CommandWire.message(command, commandId, messageId)
      val now = nowMs()
      val sendNow = port?.takeIf { ops.values.none { op -> op.thread == command.thread && blocksThread(op) } }
      val result = store.submit(NewSubmission(OperationId(newId()), env, command.thread, messageId, command.text, draftRevision, commandId, payload, now, firstAttemptAtMs = sendNow?.let { now }))
      if (result is SubmitResult.Submitted) {
        val op = restore(result.operation)
        ops[op.id] = op
        if (sendNow != null && op is Message) dispatch(op, sendNow)
      }
      result
    }

  /** Sends now on the live session, or records [ReceiptStatus.NotSent] when there is none. Never sent later on its own. */
  suspend fun control(command: ControlCommand): OperationId =
    onActor {
      val commandId = newId()
      val op = LiveControl(OperationId(newId()), command.thread, commandId, CommandWire.control(command, commandId))
      ops[op.id] = op
      port?.let { start(op, it) }
      op.id
    }

  /** A live session under grant [generation]. Messages from an older grant stay held. */
  fun connect(port: CommandPort, generation: Long) =
    post {
      this.port = port
      gen = generation
    }

  /** In-flight sends become uncertain. Their late replies still count, so an acceptance is never lost. */
  fun disconnect() =
    post {
      port = null
      for (op in ops.values) if (op.phase == ReceiptStatus.Sending) op.phase = ReceiptStatus.Uncertain
    }

  /**
   * One tap. An unknown outcome is sent again as the same command; a proven refusal becomes a new
   * command at the back of its thread's queue. A control goes only on a live session. Returns false
   * when the operation is not waiting for the user or cannot go now.
   */
  suspend fun retry(id: OperationId): Boolean =
    onActor {
      when (val op = ops[id]) {
        is Message -> !isHeld(op) && reopen(op)
        is LiveControl -> resend(op)
        is ImportedControl -> op.confirmed && resend(op)
        null -> false
      }
    }

  /**
   * Releases a held operation. A message joins the current grant at the back of its thread's queue.
   * An imported decision is sent now on the live session, once, and stays held across restarts until
   * the host accepts it; without a live session nothing changes and this returns false.
   */
  suspend fun confirm(id: OperationId): Boolean =
    onActor {
      when (val op = ops[id]) {
        is Message -> {
          if (!isHeld(op)) return@onActor false
          op.order = store.confirmMessage(op.id, gen) ?: return@onActor false
          op.gen = gen
          if (awaitsTap(op)) reopen(op)
          true
        }
        is ImportedControl -> {
          val port = port
          if (op.confirmed || port == null) return@onActor false
          op.confirmed = true
          if (op.phase is ReceiptStatus.Rejected) rekey(op)
          start(op, port)
          true
        }
        is LiveControl, null -> false
      }
    }

  /** Stops tracking an operation that is not on the wire. A message already sent may still appear in the thread. */
  suspend fun discard(id: OperationId): Boolean =
    onActor {
      val op = ops[id] ?: return@onActor false
      if (op.phase == ReceiptStatus.Sending) return@onActor false
      if (op !is LiveControl) store.delete(id)
      ops.remove(id)
      true
    }

  /** The thread shows [messageId]. Terminal: later replies about it are ignored. */
  fun echoed(thread: ThreadId, messageId: String) =
    post {
      val op = ops.values.firstOrNull { it is Message && it.thread == thread && it.kind.messageId == messageId } ?: return@post
      if (op.phase == ReceiptStatus.Echoed) return@post
      if (op.phase != ReceiptStatus.Accepted) store.delete(op.id)
      op.phase = ReceiptStatus.Echoed
    }

  /** Something a [DispatchGuard] answer depends on changed, so messages that waited on it are looked at again. */
  fun recheck() = post {}

  /** Drops settled receipts of a thread that left residency. */
  fun forget(thread: ThreadId) =
    post { ops.values.removeAll { it.thread == thread && (it.phase == ReceiptStatus.Echoed || (it !is Message && it.phase == ReceiptStatus.Accepted)) } }

  /** Cancels in-flight sends, then stops the outbox. A cancelled send counts as uncertain when the outbox opens again. */
  suspend fun close() {
    sends.cancelAndJoin()
    inbox.close()
    actor.join()
    supervisor.complete()
  }

  private suspend fun runActor() {
    var stopped: Throwable? = null
    try {
      for (first in inbox) {
        guarded { first.run() }
        while (true) {
          val next = inbox.tryReceive().getOrNull() ?: break
          guarded { next.run() }
        }
        guarded { refundProvenNonSends() }
        guarded { pump() }
        forgetOldSettled()
        publish()
      }
    } catch (failure: Throwable) {
      stopped = failure
      throw failure
    } finally {
      val reason = IllegalStateException("outbox stopped", stopped)
      inbox.close(reason)
      while (true) {
        val left = inbox.tryReceive().getOrNull() ?: break
        left.caller?.completeExceptionally(reason)
      }
    }
  }

  private inline fun guarded(block: () -> Unit) {
    try {
      block()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Throwable) {
      onError(failure)
    }
  }

  private suspend fun reopen(op: Message): Boolean {
    when (op.phase) {
      is ReceiptStatus.Rejected -> rekey(op)
      ReceiptStatus.Failed, ReceiptStatus.NotSent -> store.reopen(op.id)
      else -> return false
    }
    op.resetAttempts()
    op.phase = ReceiptStatus.Saved
    return true
  }

  private suspend fun resend(op: Op): Boolean {
    val port = port ?: return false
    when (op.phase) {
      ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent -> Unit
      is ReceiptStatus.Rejected -> rekey(op)
      else -> return false
    }
    start(op, port)
    return true
  }

  private suspend fun rekey(op: Op) {
    val commandId = newId()
    val payload = CommandWire.rekey(op.payload, commandId)
    val order = if (op is LiveControl) null else store.requeue(op.id, commandId, payload)
    if (op is Message && order != null) {
      op.order = order
      op.resetAttempts()
    }
    op.commandId = commandId
    op.payload = payload
  }

  private suspend fun pump() {
    val port = port ?: return
    val messages = ops.values.filterIsInstance<Message>().filterNot(::isHeld).sortedBy { it.order }
    val blocked = messages.filter { it.phase == ReceiptStatus.Sending }.mapTo(HashSet()) { it.thread }
    val starting = ArrayList<Message>()
    for (op in messages) {
      if (op.thread in blocked) continue
      if ((op.phase == ReceiptStatus.Saved || op.phase == ReceiptStatus.Uncertain) && op.target != null) {
        when (guard.target(op.thread, op.target)) {
          TargetRun.Ended -> {
            op.phase = ReceiptStatus.Rejected(TARGET_RUN_ENDED)
            store.markRejected(op.id, TARGET_RUN_ENDED)
            continue
          }
          TargetRun.Unsettled -> {
            blocked += op.thread
            continue
          }
          TargetRun.Active, TargetRun.Unknown -> Unit
        }
      }
      if (blocksThread(op)) blocked += op.thread
      if (op.phase != ReceiptStatus.Saved && op.phase != ReceiptStatus.Uncertain) continue
      when {
        op.attempts < maxAttempts -> starting += op
        op.unresolvedSends.isEmpty() -> {
          op.phase = ReceiptStatus.Failed
          store.markFailed(op.id)
        }
      }
    }
    if (starting.isEmpty()) return
    try {
      store.recordAttempts(starting.map { it.id to it.attempts + 1 }, nowMs())
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      for (op in starting) op.phase = if (op.attempts == 0) ReceiptStatus.NotSent else ReceiptStatus.Failed
      onError(failure)
      return
    }
    for (op in starting) {
      op.attempts++
      dispatch(op, port)
    }
  }

  /** Operations that wait for nothing, on the wire or from the user's store, are dropped oldest first past the cap. */
  private fun forgetOldSettled() {
    if (ops.size <= MAX_SETTLED) return
    var settled = ops.values.count(::isSettled)
    val each = ops.values.iterator()
    while (settled > MAX_SETTLED && each.hasNext()) {
      if (!isSettled(each.next())) continue
      each.remove()
      settled--
    }
  }

  private fun isSettled(op: Op): Boolean = op.phase == ReceiptStatus.Echoed || op.phase == ReceiptStatus.Accepted || (op is LiveControl && op.phase != ReceiptStatus.Sending)

  private suspend fun refundProvenNonSends() {
    if (!refundsDue) return
    refundsDue = false
    val refunding = ops.values.filterIsInstance<Message>().filter { it.refunds > 0 }
    if (refunding.isEmpty()) return
    try {
      store.refundAttempts(refunding.map { it.id to it.attempts - it.refunds })
      for (op in refunding) {
        op.attempts -= op.refunds
        if (op.attempts == 0 && op.phase == ReceiptStatus.Uncertain) op.phase = ReceiptStatus.Saved
      }
    } finally {
      for (op in refunding) op.refunds = 0
    }
  }

  private fun dispatch(op: Message, port: CommandPort) {
    op.unresolvedSends += start(op, port)
  }

  private fun start(op: Op, port: CommandPort): Long {
    val token = ++dispatches
    op.dispatch = token
    op.phase = ReceiptStatus.Sending
    val payload = op.payload
    sendScope.launch {
      val outcome =
        try {
          port.dispatch(payload)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          DispatchOutcome.Ambiguous(failure.toString())
        }
      post { finished(op.id, token, port, outcome) }
    }
    return token
  }

  private suspend fun finished(id: OperationId, token: Long, from: CommandPort, outcome: DispatchOutcome) {
    if ((outcome == DispatchOutcome.NotSent || outcome == DispatchOutcome.SessionLost) && port === from) port = null
    val op = ops[id] ?: return
    if (op is Message && op.unresolvedSends.remove(token) && outcome == DispatchOutcome.NotSent) {
      op.refunds++
      refundsDue = true
    }
    if (op.dispatch != token || (op.phase != ReceiptStatus.Sending && op.phase != ReceiptStatus.Uncertain)) return
    when (outcome) {
      DispatchOutcome.Accepted -> {
        op.phase = ReceiptStatus.Accepted
        if (op !is LiveControl) store.delete(id)
      }
      is DispatchOutcome.Refused -> {
        op.phase = ReceiptStatus.Rejected(outcome.reason)
        if (op !is LiveControl) store.markRejected(id, outcome.reason)
      }
      is DispatchOutcome.Ambiguous -> {
        op.phase = ReceiptStatus.Failed
        if (op !is LiveControl) store.markFailed(id)
      }
      DispatchOutcome.NotSent -> op.phase = if (op is Message) ReceiptStatus.Uncertain else ReceiptStatus.NotSent
      DispatchOutcome.SessionLost, DispatchOutcome.NoReply -> op.phase = ReceiptStatus.Uncertain
    }
  }

  private fun blocksThread(op: Op): Boolean =
    op is Message && !isHeld(op) && (op.phase == ReceiptStatus.Saved || op.phase == ReceiptStatus.Sending || op.phase == ReceiptStatus.Uncertain || op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent)

  private fun awaitsTap(op: Message): Boolean = op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent || op.phase is ReceiptStatus.Rejected

  private fun isHeld(op: Op): Boolean =
    when (op) {
      is Message -> op.gen < gen && op.phase != ReceiptStatus.Accepted && op.phase != ReceiptStatus.Echoed
      is ImportedControl -> !op.confirmed
      is LiveControl -> false
    }

  private fun restore(row: StoredOperation): Op =
    when (val kind = row.kind) {
      is OperationKind.Message -> Message(row, kind)
      OperationKind.Control -> ImportedControl(row)
    }

  private fun publish() {
    val next = LinkedHashMap<OperationId, Receipt>(ops.size)
    for (op in ops.values) next[op.id] = Receipt(op.id, op.thread, op.kind, if (isHeld(op)) ReceiptStatus.Held(holdReason(op)) else op.phase)
    if (next != _receipts.value) _receipts.value = next
  }

  private fun holdReason(op: Op): HoldReason = if (op is Message && op.gen != UserStore.IMPORTED_GEN) HoldReason.OlderGrant else HoldReason.Imported

  private fun post(task: suspend () -> Unit) {
    inbox.trySend(Task(task, null))
  }

  private suspend fun <T> onActor(block: suspend () -> T): T {
    val result = CompletableDeferred<T>()
    inbox.send(Task({ result.completeWith(runCatching { block() }) }, result))
    return result.await()
  }
}
