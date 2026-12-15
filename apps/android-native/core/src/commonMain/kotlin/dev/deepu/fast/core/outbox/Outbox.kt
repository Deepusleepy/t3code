package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.AttemptRefund
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.UserStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.ensureActive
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
 * Everything reaches the socket through one step, [leave]: it asks the [DispatchGate] and, only on
 * a yes, writes the command in the same call, so no wait on storage or on anything else can come
 * between the answer and the write. That holds for a first send, a resend, a send after a restart
 * or a confirmation, a retry, a stop and a decision alike. What the gate keeps back stays here with
 * a reason on its receipt; what it proves over is never sent, and nothing gets a new command id on
 * the way to being kept. Controls (stop and decisions) skip the per-thread order and go out only at
 * the moment the user acts, on the session their thread was checked on; nothing ever sends one
 * later on its own.
 *
 * Every call answers at once with a [Deferred], so no caller waits on storage while holding state of
 * its own, and every one of them completes: with a result, with the failure of the storage call it
 * needed, or with the reason the outbox stopped. All state is confined to one coroutine; network
 * calls run beside it and report back. A failure inside that coroutine goes to onError and never
 * stops it. What is kept in memory about operations that need nothing more is capped, apart from
 * those the user may still act on, which are never dropped to make room. Every write names the
 * outbox's grant, so none lands once the environment was paired again or forgotten.
 */
@OptIn(ExperimentalUuidApi::class)
class Outbox
private constructor(
  private val grant: GrantLease,
  private val store: UserStore,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val newId: () -> String,
  private val maxAttempts: Int,
  private val onError: (Throwable) -> Unit,
  private val gate: DispatchGate,
  stored: List<StoredOperation>,
) {
  private val owner = grant.owner
  companion object {
    /**
     * Loads the environment's stored operations before the outbox exists, so no call can see it half
     * loaded. [grant] is the grant this outbox sends through: messages stored under an older one stay
     * held, and nothing is stored once the environment was paired again.
     */
    suspend fun open(
      grant: GrantLease,
      store: UserStore,
      scope: CoroutineScope,
      nowMs: () -> Long,
      onError: (Throwable) -> Unit,
      gate: DispatchGate,
      newId: () -> String = { Uuid.random().toString() },
      maxAttempts: Int = 3,
    ): Outbox = Outbox(grant, store, scope, nowMs, newId, maxAttempts, onError, gate, store.operations(grant.owner.env))

    private const val MAX_SETTLED = 64
    private const val NO_SESSION = -1L
    private val WAIT_FOR_SESSION = GateAnswer.Wait(WaitReason.NoSession)
    private val WAIT_FOR_TAP = GateAnswer.Wait(WaitReason.SessionChanged)
  }

  private sealed class Op(val id: OperationId, val thread: ThreadId, var commandId: String, var payload: String, var phase: ReceiptStatus.Progress) {
    abstract val kind: OperationKind
    var dispatch = 0L
    var waitingOn: WaitReason? = null
  }

  private sealed class Sendable(id: OperationId, thread: ThreadId, commandId: String, payload: String, phase: ReceiptStatus.Progress) : Op(id, thread, commandId, payload, phase) {
    abstract val departure: Departure
  }

  private class Message(row: StoredOperation, override val kind: OperationKind.Message, target: RunId?, var mayHaveLeft: Boolean) : Sendable(row.id, row.thread, row.commandId, row.payload, row.status) {
    var gen = row.gen
    override val departure = Departure.Message(row.thread, target)
    var order = row.order
    var attempts = row.attempts
    val unresolvedSends = HashSet<Long>(4)
    var refunds = 0

    val target: RunId?
      get() = departure.run

    fun resetAttempts() {
      attempts = 0
      unresolvedSends.clear()
      refunds = 0
    }
  }

  private class Control(id: OperationId, command: ControlCommand, commandId: String, payload: String, shown: RequestShown?, var checkedOn: Long) :
    Sendable(id, command.thread, commandId, payload, ReceiptStatus.NotSent) {
    override val kind = OperationKind.Control(command, shown)
    override val departure = Departure.Control(command, shown)
    var superseded = false
  }

  private class Imported(row: StoredOperation) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
    override val kind = OperationKind.ImportedControl
  }

  private class Task(val run: suspend () -> Unit, val caller: CompletableDeferred<*>?)

  private val inbox = Channel<Task>(Channel.UNLIMITED, onUndeliveredElement = { it.caller?.completeExceptionally(stopReason(null)) })
  private val ops = LinkedHashMap<OperationId, Op>()
  private val _receipts = MutableStateFlow<Map<OperationId, Receipt>>(emptyMap())
  val receipts: StateFlow<Map<OperationId, Receipt>> = _receipts.asStateFlow()
  private val _awaited = MutableStateFlow<Set<ThreadId>>(emptySet())

  /**
   * Threads with a message into one of their runs that has not left yet. Such a message goes only
   * once its thread is current on the live session, so whoever answers the [DispatchGate] keeps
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
    for (row in stored) {
      ops[row.id] = restore(row)
      row.unreadable?.let(onError)
    }
    publish()
  }

  private val actor = scope.launch(supervisor, CoroutineStart.UNDISPATCHED) { runActor() }

  /**
   * Stores the message and, when its thread is free and the gate would let it go, records its first
   * attempt in the same commit. It then leaves through [leave] like everything else, so the gate is
   * asked again after the commit and an attempt that did not leave is given back.
   */
  fun send(command: MessageCommand, draftRevision: Long): Deferred<SubmitResult> =
    ask {
      val commandId = newId()
      val messageId = newId()
      val payload = CommandWire.message(command, commandId, messageId)
      val now = nowMs()
      val target = command.mode.targetRun
      val isFree = ops.values.none { op -> op.thread == command.thread && blocksThread(op) }
      val goesNow = isFree && port != null && gate.ask(Departure.Message(command.thread, target), session) == GateAnswer.Go
      val result = store.submit(NewSubmission(OperationId(newId()), grant, command.thread, messageId, command.text, draftRevision, commandId, payload, now, firstAttemptAtMs = if (goesNow) now else null))
      if (result is SubmitResult.Submitted) {
        val op = Message(result.operation, OperationKind.Message(messageId, command.text, draftRevision), target, mayHaveLeft = false)
        ops[op.id] = op
        if (goesNow && !leaveOrSettle(op)) {
          if (op.phase == ReceiptStatus.Uncertain) op.phase = ReceiptStatus.Saved
          op.refunds = 1
          refundsDue = true
        }
      }
      result
    }

  /**
   * Sends now when the gate lets it: [session], the one the caller found the thread current on, is
   * still the live one, and the thread still shows what the user acted on. [shown] is the request
   * as the user saw it. Kept back, it is [ReceiptStatus.NotSent] with the reason and waits for a
   * tap; proven over, it is [ReceiptStatus.Withheld]. Never sent later on its own.
   */
  fun control(command: ControlCommand, shown: RequestShown?, session: Long): Deferred<OperationId> =
    ask {
      val commandId = newId()
      val op = Control(OperationId(newId()), command, commandId, CommandWire.control(command, commandId), shown, session)
      ops[op.id] = op
      leaveOrSettle(op)
      op.id
    }

  /** A live session. [session] names it to the [DispatchGate] and to [control] and [retry]. */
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
   * proved it refused becomes a new command at the back of its thread's queue, but only while the
   * gate would let it go. A control goes through the gate on [session], the one its thread was just
   * checked on, and one the host refused gets its new command id only as it leaves. False when the
   * operation is not waiting for the user or cannot go now.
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
      op.order = store.confirmMessage(grant, op.id) ?: return@ask false
      op.gen = owner.gen
      if (awaitsTap(op)) reopen(op)
      true
    }

  /** Stops tracking an operation that is not on the wire. A message already sent may still appear in the thread. */
  fun discard(id: OperationId): Deferred<Boolean> =
    ask {
      val op = ops[id] ?: return@ask false
      if (op.phase == ReceiptStatus.Sending) return@ask false
      if (op !is Control) store.discard(grant, id)
      ops.remove(id)
      true
    }

  /** The thread shows [messageId]. Terminal: later replies about it are ignored. */
  fun echoed(thread: ThreadId, messageId: String) =
    post {
      val op = ops.values.firstOrNull { it is Message && it.thread == thread && it.kind.messageId == messageId } ?: return@post
      if (op.phase == ReceiptStatus.Echoed) return@post
      if (op.phase != ReceiptStatus.Accepted) store.settle(grant, op.id)
      op.phase = ReceiptStatus.Echoed
    }

  /** The thread moved on from what [id] decided: it landed or no longer applies. It is never sent again and no longer counts as waiting for the user. */
  fun superseded(id: OperationId) = post { (ops[id] as? Control)?.superseded = true }

  /** Something a [DispatchGate] answer depends on changed, so messages that waited on it are looked at again. */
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

  private fun leave(op: Sendable): GateAnswer {
    val answer = admit(op)
    op.waitingOn = (answer as? GateAnswer.Wait)?.reason
    if (answer != GateAnswer.Go) return answer
    val port = checkNotNull(port)
    if (op is Control && op.phase is ReceiptStatus.Rejected) rekeyRefused(op)
    val reply = port.dispatch(op.payload)
    val token = ++dispatches
    op.dispatch = token
    op.phase = ReceiptStatus.Sending
    if (op is Message) op.unresolvedSends += token
    sendScope.launch {
      val outcome =
        try {
          reply.await()
        } catch (abandoned: CancellationException) {
          reply.cancel()
          ensureActive()
          DispatchOutcome.SessionLost
        } catch (failure: Exception) {
          DispatchOutcome.Ambiguous(failure.toString())
        }
      post { finished(op.id, token, port, outcome) }
    }
    return answer
  }

  private fun admit(op: Sendable): GateAnswer =
    when {
      port == null -> WAIT_FOR_SESSION
      op is Control && op.checkedOn != session -> WAIT_FOR_TAP
      else -> gate.ask(op.departure, session)
    }

  private suspend fun leaveOrSettle(op: Sendable): Boolean =
    when (val answer = leave(op)) {
      GateAnswer.Go -> true
      is GateAnswer.Wait -> false
      is GateAnswer.Over -> {
        over(op, answer.reason)
        false
      }
    }

  private suspend fun over(op: Sendable, reason: OverReason) {
    when (op) {
      is Message -> {
        val refused = op.phase is ReceiptStatus.Rejected
        val told = if (!refused && (op.mayHaveLeft || op.unresolvedSends.isNotEmpty())) ReceiptStatus.Unconfirmed(reason) else ReceiptStatus.Withheld(reason)
        try {
          if (told is ReceiptStatus.Unconfirmed) store.markUnconfirmed(grant, op.id, reason) else store.markWithheld(grant, op.id, reason)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onError(failure)
          return
        }
        op.waitingOn = null
        op.phase = told
      }
      is Control -> {
        op.waitingOn = null
        op.superseded = true
        if (op.dispatch == 0L) op.phase = ReceiptStatus.Withheld(reason)
      }
    }
  }

  private suspend fun reopen(op: Message): Boolean {
    when (op.phase) {
      is ReceiptStatus.Rejected -> {
        val answer = admit(op)
        op.waitingOn = (answer as? GateAnswer.Wait)?.reason
        when (answer) {
          GateAnswer.Go -> rekeyRefused(op)
          is GateAnswer.Wait -> return false
          is GateAnswer.Over -> {
            over(op, answer.reason)
            return false
          }
        }
      }
      ReceiptStatus.Failed, ReceiptStatus.NotSent -> store.reopen(grant, op.id)
      else -> return false
    }
    op.resetAttempts()
    op.phase = if (op.mayHaveLeft) ReceiptStatus.Uncertain else ReceiptStatus.Saved
    return true
  }

  private suspend fun resend(op: Control, session: Long): Boolean {
    when (op.phase) {
      ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent, is ReceiptStatus.Rejected -> Unit
      else -> return false
    }
    op.checkedOn = session
    return leaveOrSettle(op)
  }

  private fun rekeyRefused(op: Control) {
    val commandId = newId()
    op.payload = CommandWire.rekey(op.payload, commandId)
    op.commandId = commandId
  }

  private suspend fun rekeyRefused(op: Message) {
    val commandId = newId()
    val payload = CommandWire.rekey(op.payload, commandId)
    op.order = store.requeue(grant, op.id, commandId, payload)
    op.resetAttempts()
    op.mayHaveLeft = false
    op.commandId = commandId
    op.payload = payload
  }

  private suspend fun pump() {
    val messages = ops.values.filterIsInstance<Message>().filterNot(::isHeld).sortedBy { it.order }
    val blocked = messages.filter { it.phase == ReceiptStatus.Sending }.mapTo(HashSet()) { it.thread }
    val starting = ArrayList<Message>()
    for (op in messages) {
      if (op.thread in blocked) continue
      if (isWaiting(op)) {
        val answer = admit(op)
        op.waitingOn = (answer as? GateAnswer.Wait)?.reason
        when (answer) {
          GateAnswer.Go ->
            when {
              op.attempts < maxAttempts -> starting += op
              op.unresolvedSends.isEmpty() -> {
                op.phase = ReceiptStatus.Failed
                store.markFailed(grant, op.id)
              }
            }
          is GateAnswer.Wait -> Unit
          is GateAnswer.Over -> over(op, answer.reason)
        }
      }
      if (blocksThread(op)) blocked += op.thread
    }
    if (starting.isEmpty()) return
    try {
      store.startAttempts(grant, starting.map { it.id to it.attempts + 1 }, nowMs())
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      for (op in starting) op.phase = if (op.mayHaveLeft || op.attempts > 0) ReceiptStatus.Failed else ReceiptStatus.NotSent
      onError(failure)
      return
    }
    val returned = ArrayList<AttemptRefund>()
    for (op in starting) {
      val answer = leave(op)
      if (answer == GateAnswer.Go) {
        op.attempts++
      } else {
        returned += AttemptRefund(op.id, op.attempts, neverLeft = !op.mayHaveLeft && op.attempts == 0, withheld = null)
        if (answer is GateAnswer.Over) over(op, answer.reason)
      }
    }
    if (returned.isNotEmpty()) store.refundAttempts(grant, returned)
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

  private fun isSettled(op: Op): Boolean =
    when (op) {
      is Message -> op.phase == ReceiptStatus.Echoed || op.phase == ReceiptStatus.Accepted
      is Control -> op.phase == ReceiptStatus.Accepted || (op.superseded && op.phase != ReceiptStatus.Sending)
      is Imported -> false
    }

  private suspend fun refundProvenNonSends() {
    if (!refundsDue) return
    val refunding = ops.values.filterIsInstance<Message>().filter { it.refunds > 0 }
    val refunds =
      refunding.map { op ->
        val attempts = op.attempts - op.refunds
        val neverLeft = !op.mayHaveLeft && attempts == 0
        AttemptRefund(op.id, attempts, neverLeft, withheld = (op.phase as? ReceiptStatus.Unconfirmed)?.reason?.takeIf { neverLeft })
      }
    if (refunds.isNotEmpty()) store.refundAttempts(grant, refunds)
    refundsDue = false
    for ((op, refund) in refunding.zip(refunds)) {
      op.attempts = refund.attempts
      op.refunds = 0
      when {
        refund.withheld != null -> op.phase = ReceiptStatus.Withheld(refund.withheld)
        refund.neverLeft && op.phase == ReceiptStatus.Uncertain -> op.phase = ReceiptStatus.Saved
      }
    }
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
        op.mayHaveLeft = true
      }
    }
    if (op.dispatch != token || !takesReply(op.phase, outcome)) return
    when (outcome) {
      DispatchOutcome.Accepted -> {
        op.phase = ReceiptStatus.Accepted
        if (op !is Control) store.settle(grant, id)
      }
      is DispatchOutcome.Refused -> {
        op.phase = ReceiptStatus.Rejected(outcome.reason)
        if (op !is Control) store.markRejected(grant, id, outcome.reason)
      }
      is DispatchOutcome.Ambiguous -> {
        op.phase = ReceiptStatus.Failed
        if (op !is Control) store.markFailed(grant, id)
      }
      DispatchOutcome.NotSent -> op.phase = if (op is Message) ReceiptStatus.Uncertain else ReceiptStatus.NotSent
      DispatchOutcome.SessionLost, DispatchOutcome.NoReply -> op.phase = ReceiptStatus.Uncertain
    }
  }

  private fun takesReply(phase: ReceiptStatus.Progress, outcome: DispatchOutcome): Boolean =
    phase == ReceiptStatus.Sending || phase == ReceiptStatus.Uncertain || (phase is ReceiptStatus.Unconfirmed && (outcome == DispatchOutcome.Accepted || outcome is DispatchOutcome.Refused))

  private fun isWaiting(op: Message): Boolean = op.phase == ReceiptStatus.Saved || op.phase == ReceiptStatus.Uncertain

  private fun blocksThread(op: Op): Boolean =
    op is Message && !isHeld(op) && (isWaiting(op) || op.phase == ReceiptStatus.Sending || op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent)

  private fun awaitsTap(op: Message): Boolean = op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent || op.phase is ReceiptStatus.Rejected

  private fun isHeld(op: Op): Boolean =
    when (op) {
      is Message -> op.gen < owner.gen && op.phase != ReceiptStatus.Accepted && op.phase != ReceiptStatus.Echoed
      is Imported -> true
      is Control -> false
    }

  private fun restore(row: StoredOperation): Op =
    when (val kind = row.kind) {
      is OperationKind.Message -> Message(row, kind, CommandWire.targetRun(row.payload), mayHaveLeft = row.firstSentAtMs != null || row.attempts > 0)
      is OperationKind.Control, OperationKind.ImportedControl -> Imported(row)
    }

  private fun publish() {
    val next = LinkedHashMap<OperationId, Receipt>(ops.size)
    for (op in ops.values) {
      val isHeld = isHeld(op)
      next[op.id] = Receipt(op.id, op.thread, op.kind, if (isHeld) ReceiptStatus.Held(holdReason(op)) else op.phase, if (isHeld) null else op.waitingOn)
    }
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
