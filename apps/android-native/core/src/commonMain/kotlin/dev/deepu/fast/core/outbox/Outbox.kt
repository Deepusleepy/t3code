package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.AttemptRefund
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.UserStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
 * One grant's outbox. Messages are durable: each is stored with its exact payload before its first
 * send, sent in order per thread one at a time, and resent with the same command id while the
 * outcome is unknown, up to a budget counted before each send. A send proven never to have left
 * gives its attempt back. Only the host proving it refused a command lets a retry use a new command
 * id; nothing this device works out on its own does.
 *
 * A message into a run leaves only while a [DispatchGuard] proves that run active on the session it
 * would leave on, and that is asked again after every wait on storage. Controls (stop and
 * decisions) skip the per-thread order and go out only at the moment the user acts, on the session
 * their thread was checked on; nothing ever sends one later on its own.
 *
 * Every call answers at once with a [Deferred], so no caller waits on storage while holding state of
 * its own, and every one of them completes: with a result, with the failure of the storage call it
 * needed, or with the reason the outbox stopped. All state is confined to one coroutine; network
 * calls run beside it and report back. A failure inside that coroutine goes to onError and never
 * stops it. What is kept in memory about operations that need nothing more is capped, apart from
 * those the user may still act on, which are never dropped to make room.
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
  private val gen: Long,
  stored: List<StoredOperation>,
) {
  companion object {
    /**
     * Loads the environment's stored operations before the outbox exists, so no call can see it half
     * loaded. [gen] is the grant this outbox sends through: messages stored under an older one stay
     * held, and nothing is stored once the environment was paired again.
     */
    suspend fun open(
      env: EnvironmentId,
      gen: Long,
      store: UserStore,
      scope: CoroutineScope,
      nowMs: () -> Long,
      onError: (Throwable) -> Unit,
      guard: DispatchGuard,
      newId: () -> String = { Uuid.random().toString() },
      maxAttempts: Int = 3,
    ): Outbox = Outbox(env, store, scope, nowMs, newId, maxAttempts, onError, guard, gen, store.operations(env))

    /** Why a message into a run was held back: the run it names is no longer active. */
    const val TARGET_RUN_ENDED = "TargetRunEnded"

    /** Why a message into a run was held back: its thread is gone. */
    const val TARGET_THREAD_GONE = "TargetThreadGone"
    private const val MAX_SETTLED = 64
    private const val NO_SESSION = -1L
  }

  private sealed class Op(val id: OperationId, val thread: ThreadId, var commandId: String, var payload: String, var phase: ReceiptStatus.Progress) {
    abstract val kind: OperationKind
    var dispatch = 0L
  }

  /** [left] is true once a send of the current command id may have reached the host. */
  private class Message(row: StoredOperation, override val kind: OperationKind.Message, var left: Boolean) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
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

  /** [superseded] is set once the thread showed that the decision no longer applies. It is never sent after that. */
  private class Control(id: OperationId, command: ControlCommand, commandId: String, payload: String, shown: RequestShown?) : Op(id, command.thread, commandId, payload, ReceiptStatus.NotSent) {
    override val kind = OperationKind.Control(command, shown)
    var superseded = false
  }

  private class Imported(row: StoredOperation) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
    override val kind = OperationKind.ImportedControl
  }

  private class Task(val run: suspend () -> Unit, val caller: CompletableDeferred<*>?)

  private val inbox = Channel<Task>(Channel.UNLIMITED)
  private val ops = LinkedHashMap<OperationId, Op>()
  private val _receipts = MutableStateFlow<Map<OperationId, Receipt>>(emptyMap())
  val receipts: StateFlow<Map<OperationId, Receipt>> = _receipts.asStateFlow()
  private val _awaited = MutableStateFlow<Set<ThreadId>>(emptySet())

  /**
   * Threads with a message into one of their runs that has not left yet. Such a message goes only
   * once its thread is current on the live session, so whoever answers the [DispatchGuard] keeps
   * these subscribed, with or without a screen open, and calls [recheck] when one caught up.
   */
  val awaited: StateFlow<Set<ThreadId>> = _awaited.asStateFlow()
  private var port: CommandPort? = null
  private var session = NO_SESSION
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

  /**
   * Stores the message and, when its thread is free on a live session, records its first attempt in
   * the same commit and sends it. A message into a run takes that short way only while its run is
   * proven active, before the commit and again after it.
   */
  fun send(command: MessageCommand, draftRevision: Long): Deferred<SubmitResult> =
    ask {
      val commandId = newId()
      val messageId = newId()
      val payload = CommandWire.message(command, commandId, messageId)
      val now = nowMs()
      val target = target(command.mode)
      val sendNow = port?.takeIf { ops.values.none { op -> op.thread == command.thread && blocksThread(op) } && (target == null || holds(command.thread, target)) }
      val result = store.submit(NewSubmission(OperationId(newId()), env, gen, command.thread, messageId, command.text, draftRevision, commandId, payload, now, firstAttemptAtMs = sendNow?.let { now }))
      if (result is SubmitResult.Submitted) {
        val op = Message(result.operation, OperationKind.Message(messageId, command.text, draftRevision), left = false)
        ops[op.id] = op
        when {
          sendNow == null -> Unit
          target == null || holds(command.thread, target) -> dispatch(op, sendNow)
          else -> {
            op.phase = ReceiptStatus.Saved
            op.refunds = 1
            refundsDue = true
          }
        }
      }
      result
    }

  /**
   * Sends now when [session] is still the live session, and records [ReceiptStatus.NotSent] when it
   * is not. [session] is the one the caller found the thread current on; [shown] is what the user
   * decided on. Never sent later on its own.
   */
  fun control(command: ControlCommand, shown: RequestShown?, session: Long): Deferred<OperationId> =
    ask {
      val commandId = newId()
      val op = Control(OperationId(newId()), command, commandId, CommandWire.control(command, commandId), shown)
      ops[op.id] = op
      live(session)?.let { start(op, it) }
      op.id
    }

  /** A live session. [session] names it to the [DispatchGuard] and to [control] and [retry]. */
  fun connect(port: CommandPort, session: Long) =
    post {
      this.port = port
      this.session = session
    }

  /** In-flight sends become uncertain. Their late replies still count, so an acceptance is never lost. */
  fun disconnect() =
    post {
      port = null
      session = NO_SESSION
      for (op in ops.values) if (op.phase == ReceiptStatus.Sending) op.phase = ReceiptStatus.Uncertain
    }

  /**
   * One tap, through the thread the operation belongs to; through any other [thread] nothing
   * happens. A message whose outcome is unknown goes again as the same command, and one the host
   * proved it refused becomes a new command at the back of its thread's queue. A control goes only
   * when [session] is still the live session, which is the one its thread was just checked on.
   * False when the operation is not waiting for the user or cannot go now.
   */
  fun retry(id: OperationId, thread: ThreadId, session: Long): Deferred<Boolean> =
    ask {
      val op = ops[id]
      if (op == null || op.thread != thread) return@ask false
      when (op) {
        is Message -> !isHeld(op) && reopen(op)
        is Control -> !op.superseded && resend(op, session)
        is Imported -> false
      }
    }

  /**
   * Releases a held message: it joins the current grant at the back of its thread's queue, and from
   * there it is checked like any other before it leaves. A decision the old app queued is never
   * released, because nothing records what the user saw.
   */
  fun confirm(id: OperationId): Deferred<Boolean> =
    ask {
      val op = ops[id] as? Message ?: return@ask false
      if (!isHeld(op)) return@ask false
      op.order = store.confirmMessage(op.id, gen) ?: return@ask false
      op.gen = gen
      if (awaitsTap(op)) reopen(op)
      true
    }

  /** Stops tracking an operation that is not on the wire. A message already sent may still appear in the thread. */
  fun discard(id: OperationId): Deferred<Boolean> =
    ask {
      val op = ops[id] ?: return@ask false
      if (op.phase == ReceiptStatus.Sending) return@ask false
      if (op !is Control) store.delete(id)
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

  /** The thread moved on from what [id] decided: it landed or no longer applies. It is never sent again and no longer counts as waiting for the user. */
  fun superseded(id: OperationId) = post { (ops[id] as? Control)?.superseded = true }

  /** Something a [DispatchGuard] answer depends on changed, so messages that waited on it are looked at again. */
  fun recheck() = post {}

  /** Drops what needs nothing more of a thread that left residency. */
  fun forget(thread: ThreadId) = post { ops.values.removeAll { it.thread == thread && (it.phase == ReceiptStatus.Echoed || (it is Control && isSettled(it))) } }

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
      val reason = stopReason(stopped)
      inbox.close(reason)
      while (true) {
        val left = inbox.tryReceive().getOrNull() ?: break
        left.caller?.completeExceptionally(reason)
      }
    }
  }

  private fun stopReason(cause: Throwable?) = IllegalStateException("outbox stopped", cause)

  private inline fun guarded(block: () -> Unit) {
    try {
      block()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Throwable) {
      onError(failure)
    }
  }

  private fun target(mode: SendMode): RunId? =
    when (mode) {
      is SendMode.Steer -> mode.run
      is SendMode.Restart -> mode.run
      SendMode.Auto, SendMode.Queue -> null
    }

  private fun holds(thread: ThreadId, run: RunId): Boolean = guard.target(thread, run, session) == TargetEvidence.Holds

  private fun live(session: Long): CommandPort? = port?.takeIf { this.session == session }

  private suspend fun reopen(op: Message): Boolean {
    when (op.phase) {
      is ReceiptStatus.Rejected -> rekey(op)
      ReceiptStatus.Failed, ReceiptStatus.NotSent -> store.reopen(op.id)
      else -> return false
    }
    op.resetAttempts()
    op.phase = if (op.left) ReceiptStatus.Uncertain else ReceiptStatus.Saved
    return true
  }

  private suspend fun resend(op: Control, session: Long): Boolean {
    val port = live(session) ?: return false
    when (op.phase) {
      ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent -> Unit
      is ReceiptStatus.Rejected -> rekey(op)
      else -> return false
    }
    start(op, port)
    return true
  }

  /** Only for an operation the host proved it refused: nothing of the old command was committed, so a new one cannot double it. */
  private suspend fun rekey(op: Op) {
    val commandId = newId()
    val payload = CommandWire.rekey(op.payload, commandId)
    if (op is Message) {
      op.order = store.requeue(op.id, commandId, payload)
      op.resetAttempts()
      op.left = false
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
      val evidence = if (isWaiting(op)) evidence(op) else TargetEvidence.Unsettled
      if (evidence is TargetEvidence.Gone) stopForGood(op, evidence)
      if (blocksThread(op)) blocked += op.thread
      if (evidence != TargetEvidence.Holds) continue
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
      for (op in starting) op.phase = if (op.left || op.attempts > 0) ReceiptStatus.Failed else ReceiptStatus.NotSent
      onError(failure)
      return
    }
    val returned = ArrayList<AttemptRefund>()
    for (op in starting) {
      val evidence = evidence(op)
      if (evidence == TargetEvidence.Holds) {
        op.attempts++
        dispatch(op, port)
      } else {
        returned += AttemptRefund(op.id, op.attempts, neverLeft = !op.left && op.attempts == 0)
        if (evidence is TargetEvidence.Gone) stopForGood(op, evidence)
      }
    }
    if (returned.isNotEmpty()) store.refundAttempts(returned)
  }

  /** Whether [op] may leave now. A message the host may place itself always may. */
  private fun evidence(op: Message): TargetEvidence = if (op.target == null) TargetEvidence.Holds else guard.target(op.thread, op.target, session)

  /** A message into a run that is gone is never sent again. Which way it stops says whether it may have reached the host. */
  private fun stopForGood(op: Message, gone: TargetEvidence.Gone) {
    op.phase = if (op.left || op.attempts > 0) ReceiptStatus.Unconfirmed(gone.reason) else ReceiptStatus.Withheld(gone.reason)
  }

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

  /** True when nothing more can happen to [op] and the user has nothing left to do about it. */
  private fun isSettled(op: Op): Boolean =
    when (op) {
      is Message -> op.phase == ReceiptStatus.Echoed || op.phase == ReceiptStatus.Accepted
      is Control -> op.phase == ReceiptStatus.Accepted || (op.superseded && op.phase != ReceiptStatus.Sending)
      is Imported -> false
    }

  private suspend fun refundProvenNonSends() {
    if (!refundsDue) return
    refundsDue = false
    val refunding = ops.values.filterIsInstance<Message>().filter { it.refunds > 0 }
    if (refunding.isEmpty()) return
    try {
      store.refundAttempts(refunding.map { AttemptRefund(it.id, it.attempts - it.refunds, neverLeft = !it.left && it.attempts == it.refunds) })
      for (op in refunding) {
        op.attempts -= op.refunds
        if (op.attempts == 0 && !op.left && (op.phase == ReceiptStatus.Uncertain || op.phase is ReceiptStatus.Unconfirmed)) op.phase = ReceiptStatus.Saved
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
    if ((outcome == DispatchOutcome.NotSent || outcome == DispatchOutcome.SessionLost) && port === from) {
      port = null
      session = NO_SESSION
    }
    val op = ops[id] ?: return
    if (op is Message && op.unresolvedSends.remove(token)) {
      if (outcome == DispatchOutcome.NotSent) {
        op.refunds++
        refundsDue = true
      } else {
        op.left = true
      }
    }
    if (op.dispatch != token || (op.phase != ReceiptStatus.Sending && op.phase != ReceiptStatus.Uncertain)) return
    when (outcome) {
      DispatchOutcome.Accepted -> {
        op.phase = ReceiptStatus.Accepted
        if (op !is Control) store.delete(id)
      }
      is DispatchOutcome.Refused -> {
        op.phase = ReceiptStatus.Rejected(outcome.reason)
        if (op !is Control) store.markRejected(id, outcome.reason)
      }
      is DispatchOutcome.Ambiguous -> {
        op.phase = ReceiptStatus.Failed
        if (op !is Control) store.markFailed(id)
      }
      DispatchOutcome.NotSent -> op.phase = if (op is Message) ReceiptStatus.Uncertain else ReceiptStatus.NotSent
      DispatchOutcome.SessionLost, DispatchOutcome.NoReply -> op.phase = ReceiptStatus.Uncertain
    }
  }

  private fun isWaiting(op: Message): Boolean = op.phase == ReceiptStatus.Saved || op.phase == ReceiptStatus.Uncertain

  private fun blocksThread(op: Op): Boolean =
    op is Message && !isHeld(op) && (isWaiting(op) || op.phase == ReceiptStatus.Sending || op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent)

  private fun awaitsTap(op: Message): Boolean = op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent || op.phase is ReceiptStatus.Rejected

  private fun isHeld(op: Op): Boolean =
    when (op) {
      is Message -> op.gen < gen && op.phase != ReceiptStatus.Accepted && op.phase != ReceiptStatus.Echoed
      is Imported -> true
      is Control -> false
    }

  private fun restore(row: StoredOperation): Op =
    when (val kind = row.kind) {
      is OperationKind.Message -> Message(row, kind, left = row.firstSentAtMs != null || row.attempts > 0)
      is OperationKind.Control, OperationKind.ImportedControl -> Imported(row)
    }

  private fun publish() {
    val next = LinkedHashMap<OperationId, Receipt>(ops.size)
    for (op in ops.values) next[op.id] = Receipt(op.id, op.thread, op.kind, if (isHeld(op)) ReceiptStatus.Held(holdReason(op)) else op.phase)
    if (next != _receipts.value) _receipts.value = next
    var waiting: HashSet<ThreadId>? = null
    for (op in ops.values) if (op is Message && op.target != null && isWaiting(op) && !isHeld(op)) (waiting ?: HashSet<ThreadId>().also { waiting = it }).add(op.thread)
    val awaited = waiting ?: emptySet()
    if (awaited != _awaited.value) _awaited.value = awaited
  }

  private fun holdReason(op: Op): HoldReason = if (op is Message && op.gen != UserStore.IMPORTED_GEN) HoldReason.OlderGrant else HoldReason.Imported

  private fun post(task: suspend () -> Unit) {
    inbox.trySend(Task(task, null))
  }

  private fun <T> ask(block: suspend () -> T): Deferred<T> {
    val result = CompletableDeferred<T>()
    if (inbox.trySend(Task({ result.completeWith(runCatching { block() }) }, result)).isFailure) result.completeExceptionally(stopReason(null))
    return result
  }
}
