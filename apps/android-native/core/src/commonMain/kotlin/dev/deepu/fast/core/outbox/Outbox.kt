package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.persist.AttemptRefund
import dev.deepu.fast.core.persist.DraftRemainder
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.NewControl
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.UnreadableOperation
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What a tap on an operation led to. */
enum class Reopened {
  /** It is on its way. */
  Going,

  /** It goes once the gate lets it: a message waits here for that on its own, a control waits for the next tap. */
  Waiting,

  /** What it acted on is over. It will never go. */
  Over,

  /** Nothing to do: the operation is unknown here, belongs to another thread, or is not waiting for a tap. */
  Unknown,
}

/** An operation as the caller last saw it: [attempt] is [Receipt.attempt] from that receipt. */
class Seen(val operation: OperationId, val attempt: Long)

sealed interface ControlResult {
  data class Stored(val id: OperationId) : ControlResult

  /** The thread already holds a control for that request or run. Nothing was stored or sent. */
  data class Duplicate(val holder: OperationId) : ControlResult

  /** It was to replace a control the thread no longer holds. Nothing was stored or sent. */
  data object Gone : ControlResult
}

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
  private val elapsedMs: () -> Long,
  private val newId: () -> String,
  private val maxAttempts: Int,
  private val onError: (Throwable) -> Unit,
  private val gate: DispatchGate,
  private val uploader: Uploader,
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
      readAtOpen: List<StoredOperation>? = null,
      uploader: Uploader = Uploader.NONE,
    ): Outbox {
      val start = kotlin.time.TimeSource.Monotonic.markNow()
      return openTimed(grant, store, scope, nowMs, { start.elapsedNow().inWholeMilliseconds }, onError, gate, newId, maxAttempts, readAtOpen, uploader)
    }

    internal suspend fun openTimed(
      grant: GrantLease,
      store: UserStore,
      scope: CoroutineScope,
      nowMs: () -> Long,
      elapsedMs: () -> Long,
      onError: (Throwable) -> Unit,
      gate: DispatchGate,
      newId: () -> String = { Uuid.random().toString() },
      maxAttempts: Int = 3,
      readAtOpen: List<StoredOperation>? = null,
      uploader: Uploader = Uploader.NONE,
    ): Outbox = Outbox(grant, store, scope, nowMs, elapsedMs, newId, maxAttempts, onError, gate, uploader, readAtOpen ?: store.operations(grant.owner.env))

    private const val MAX_SETTLED = 64
    private const val NO_SESSION = -1L
    private val WAIT_FOR_SESSION = GateAnswer.Wait(WaitReason.NoSession)
    private val WAIT_FOR_TAP = GateAnswer.Wait(WaitReason.SessionChanged)
    private val UPLOAD_FIRST = GateAnswer.Wait(WaitReason.Uploading)
    private const val MAX_UPLOAD_RETRIES = 5
    private const val UPLOAD_BACKOFF_MS = 1_000L
    private const val MAX_UPLOAD_BACKOFF_MS = 30_000L
  }

  private class Upload(val id: OperationId, val job: Job)

  private sealed class Op(val id: OperationId, val thread: ThreadId, var commandId: String, var payload: String, var phase: ReceiptStatus.Progress) {
    abstract val kind: OperationKind
    var dispatch = 0L
    var waitingOn: WaitReason? = null
  }

  private sealed class Sendable(id: OperationId, thread: ThreadId, commandId: String, payload: String, phase: ReceiptStatus.Progress, var attempts: Int, var mayHaveLeft: Boolean) :
    Op(id, thread, commandId, payload, phase) {
    abstract val departure: Departure
    val unresolvedSends = HashSet<Long>(4)
    var refunds = 0

    fun resetAttempts() {
      attempts = 0
      unresolvedSends.clear()
      refunds = 0
    }
  }

  private class Message(row: StoredOperation, override var kind: OperationKind.Message, mayHaveLeft: Boolean, var pausedSeen: Set<RunId>, val checkedOn: Long? = if (row.shown == CommandWire.SESSION_REDIRECT) NO_SESSION else null) :
    Sendable(row.id, row.thread, row.commandId, row.payload, row.status, row.attempts, mayHaveLeft) {
    var gen = row.gen

    fun expiredOn(session: Long): Boolean = checkedOn != null && checkedOn != session

    /** Images the payload still names by this device's ids. While any is left the message never leaves. */
    var locals: List<String> = kind.shown.attachments.map { it.id }.filter(ImageRules::isLocal)
    var uploadTries = 0
    var uploadAfter = 0L
    val target: RunId?
      get() = kind.shown.mode.targetRun

    override val departure: Departure.Message
      get() = Departure.Message(thread, target, pausedSeen.takeUnless { mayHaveLeft || unresolvedSends.isNotEmpty() }, steer = kind.shown.mode is SendMode.Steer)
    var order = row.order

    var armed = false
  }

  private class Control(id: OperationId, command: ControlCommand, commandId: String, payload: String, shown: RequestShown?, var checkedOn: Long, phase: ReceiptStatus.Progress, attempts: Int, mayHaveLeft: Boolean, var gen: Long, val lostItsCard: Boolean = false) :
    Sendable(id, command.thread, commandId, payload, phase, attempts, mayHaveLeft) {
    override val kind = OperationKind.Control(command, shown)
    override val departure = Departure.Control(command, shown)
    val key = ControlKey.of(command)
    var superseded = false
    var acceptedAt = Seq.None
  }

  private class StoredUnreadable(row: StoredOperation) : Op(row.id, row.thread, row.commandId, row.payload, row.status) {
    override val kind = OperationKind.UnreadableControl
  }

  private class Task(val run: suspend () -> Unit, val caller: CompletableDeferred<*>?)

  private val inbox = Channel<Task>(Channel.UNLIMITED, onUndeliveredElement = { it.caller?.completeExceptionally(stopReason(null)) })
  private val ops = LinkedHashMap<OperationId, Op>()
  private val _receipts = MutableStateFlow<Map<OperationId, Receipt>>(emptyMap())
  val receipts: StateFlow<Map<OperationId, Receipt>> = _receipts.asStateFlow()
  private val _awaited = MutableStateFlow<Set<ThreadId>>(emptySet())

  /**
   * Threads with a message into one of their runs that has not left yet, or with a message that has
   * not left yet at all, which must not start paused messages the user was not shown. Such a message
   * may wait for its thread to be current on the live session, so whoever answers the [DispatchGate] keeps
   * these subscribed, with or without a screen open, and calls [recheck] when one caught up or gave up.
   */
  val awaited: StateFlow<Set<ThreadId>> = _awaited.asStateFlow()
  private var port: CommandPort? = null
  private var session = NO_SESSION
  private var dispatches = 0L
  private var refundsDue = false
  private var uploading: Upload? = null
  private val supervisor = SupervisorJob(scope.coroutineContext[Job])
  private val sends = SupervisorJob(supervisor)
  private val sendScope = CoroutineScope(scope.coroutineContext + sends)

  init {
    for (row in stored) {
      ops[row.id] = restore(row)
      row.unreadable?.let { onError(UnreadableOperation(row.id, it.stored)) }
    }
    publish()
  }

  private val actor = scope.launch(supervisor, CoroutineStart.UNDISPATCHED) { runActor() }

  /** A fresh id for an operation or a message. */
  fun freshId(): String = newId()

  /**
   * Stores the message as [operation] and, when its thread is free and the gate would let it go,
   * records its first attempt in the same commit, with the draft it leaves behind. It then leaves
   * through [leave] like everything else, so the gate is asked again after the commit and an attempt
   * that did not leave is given back.
   */
  fun send(operation: OperationId, messageId: String, command: MessageCommand, draftRevision: Long, remainder: DraftRemainder? = null, pausedSeen: Set<RunId> = emptySet()): Deferred<SubmitResult> =
    ask {
      val commandId = newId()
      val payload = CommandWire.message(command, commandId, messageId)
      val now = nowMs()
      val target = command.mode.targetRun
      val checkedOn = (command.mode as? SendMode.Steer)?.checkedOn
      val images = command.attachments.map { it.id }.filter(ImageRules::isLocal)
      val isFree = ops.values.none { op -> op.thread == command.thread && blocksThread(op) }
      val goesNow = (checkedOn == null || checkedOn == session) && images.isEmpty() && isFree && port != null && gate.ask(Departure.Message(command.thread, target, pausedSeen, steer = command.mode is SendMode.Steer), session) == GateAnswer.Go
      val result = store.submit(NewSubmission(operation, grant, command.thread, messageId, command.text, draftRevision, commandId, payload, now, firstAttemptAtMs = if (goesNow) now else null, remainder = remainder, images = images, shown = checkedOn?.let { CommandWire.SESSION_REDIRECT }))
      if (result is SubmitResult.Submitted) {
        val op = Message(result.operation, OperationKind.Message(messageId, command.text, CommandWire.shown(command, messageId, now)), mayHaveLeft = false, pausedSeen, checkedOn)
        ops[op.id] = op
        if (goesNow && !leaveOrSettle(op)) {
          if (op.phase == ReceiptStatus.Uncertain) op.phase = ReceiptStatus.Saved
          op.refunds = 1
          refundsDue = true
        }
        publish()
      }
      result
    }

  /**
   * Stores the control as [operation], with its first attempt when the gate lets it go, and then
   * sends it: [session], the one the caller found the thread current on, is still the live one, and
   * the thread still shows what the user acted on. [shown] is the request as the user saw it. Kept
   * back, it is [ReceiptStatus.NotSent] with the reason and waits for a tap; proven over, it is
   * [ReceiptStatus.Withheld]. Never sent later on its own.
   *
   * A thread holds one control per request, and one per run for a stop. When the key already has
   * one, nothing is stored or sent and the answer names it, unless [replaces] names that holder at
   * the attempt it still is at and the holder provably did not apply: then the holder is deleted and
   * this one stored in the same commit.
   */
  fun control(operation: OperationId, command: ControlCommand, shown: RequestShown?, session: Long, replaces: Seen? = null): Deferred<ControlResult> =
    ask {
      val key = ControlKey.of(command)
      val holder = ops.values.firstOrNull { it is Control && it.key == key && !(key.freedWhenSettled && (isSettled(it) || it.superseded || it.phase is ReceiptStatus.Withheld)) } as Control?
      if (holder == null && replaces != null) return@ask ControlResult.Gone
      if (holder != null && !(replaces != null && replaces.operation == holder.id && replaces.attempt == holder.dispatch && provablyNotApplied(holder))) {
        return@ask ControlResult.Duplicate(holder.id)
      }
      val commandId = newId()
      val op = Control(operation, command, commandId, CommandWire.control(command, commandId), shown, session, ReceiptStatus.NotSent, attempts = 0, mayHaveLeft = false, gen = owner.gen)
      val first = admit(op)
      val goesNow = first == GateAnswer.Go
      val now = nowMs()
      store.storeControl(grant, NewControl(op.id, op.thread, commandId, op.payload, shown?.let(ModelBlobs.shown::encode) ?: CommandWire.controlContext(command), now, firstAttemptAtMs = if (goesNow) now else null), holder?.id)
      if (holder != null) ops.remove(holder.id)
      ops[op.id] = op
      when (first) {
        GateAnswer.Go -> {
          op.attempts = 1
          if (!leaveOrSettle(op)) {
            op.refunds = 1
            refundsDue = true
          }
        }
        is GateAnswer.Wait -> op.waitingOn = first.reason
        is GateAnswer.Over -> over(op, first.reason)
      }
      ControlResult.Stored(op.id)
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
   * proved it refused becomes a new command at the back of its thread's queue once the gate lets it:
   * until then it stays armed here and goes on its own when it can. A control goes through the gate
   * on [session], the one its thread was just checked on, and one the host refused gets its new
   * command id only as it leaves; a control that must wait is never armed. A message may from then
   * on start [startsPaused], the paused runs the tapped row warned it would start, and no others.
   */
  fun retry(id: OperationId, thread: ThreadId, session: Long, startsPaused: Set<RunId> = emptySet()): Deferred<Reopened> =
    ask {
      val op = ops[id]
      if (op == null || op.thread != thread) return@ask Reopened.Unknown
      when (op) {
        is Message -> {
          if (isHeld(op)) return@ask Reopened.Unknown
          if (startsPaused.isNotEmpty()) op.pausedSeen += startsPaused
          if (op.waitingOn == WaitReason.WouldStartPaused) reopened(op, admit(op)) else reopen(op)
        }
        is Control -> if (op.superseded || op.lostItsCard) Reopened.Unknown else resend(op, session)
        is StoredUnreadable -> Reopened.Unknown
      }
    }

  /**
   * Releases a held message of [thread]: it joins the current grant at the back of its thread's
   * queue, and from there it is checked like any other before it leaves; one the host refused is
   * reopened and armed like a retry. A message whose own status is over is not released, and a
   * control this version cannot read back never is, because nothing proves what the user saw.
   */
  fun confirm(id: OperationId, thread: ThreadId): Deferred<Reopened> =
    ask {
      val op = ops[id] as? Message ?: return@ask Reopened.Unknown
      if (op.thread != thread || !isHeld(op)) return@ask Reopened.Unknown
      if (isOver(op.phase)) return@ask Reopened.Over
      op.order = store.confirmMessage(grant, op.id) ?: return@ask Reopened.Unknown
      op.gen = owner.gen
      if (awaitsTap(op)) reopen(op) else reopened(op, admit(op))
    }

  /**
   * Stops tracking an operation that is not on the wire, as [seen] last showed it: nothing happens
   * once it went out again since. A message already sent may still appear in the thread. A control
   * is dropped only once it provably did not apply.
   */
  fun discard(seen: Seen): Deferred<Boolean> =
    ask {
      val op = ops[seen.operation] ?: return@ask false
      if (op.dispatch != seen.attempt || op.phase == ReceiptStatus.Sending) return@ask false
      if (op is Control && !provablyNotApplied(op)) return@ask false
      store.discard(grant, op.id)
      ops.remove(op.id)
      uploading?.takeIf { it.id == op.id }?.let { upload ->
        upload.job.cancel()
        uploading = null
      }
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

  internal fun retireStop(id: OperationId) = post {
    val op = ops[id] as? Control ?: return@post
    if (op.kind.command !is ControlCommand.Stop) return@post
    if (op.phase != ReceiptStatus.Accepted) store.settle(grant, id)
    ops.remove(id)
  }

  /** The thread moved on from what [id] decided: it landed or no longer applies. It is never sent again and no longer counts as waiting for the user. */
  fun superseded(id: OperationId) =
    post {
      val op = ops[id] as? Control ?: return@post
      if (op.superseded) return@post
      if (op.kind.command !is ControlCommand.EditQueued) store.settle(grant, op.id)
      op.superseded = true
    }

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

  private inline fun <T> orReported(fallback: T, block: () -> T): T =
    try {
      block()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      fallback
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

  private fun leave(op: Sendable): GateAnswer {
    val answer = admit(op)
    op.waitingOn = (answer as? GateAnswer.Wait)?.reason
    if (answer != GateAnswer.Go) return answer
    val port = checkNotNull(port)
    val reply = port.dispatch(op.payload)
    val token = ++dispatches
    op.dispatch = token
    op.phase = ReceiptStatus.Sending
    op.unresolvedSends += token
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
      op is Message && op.expiredOn(session) -> GateAnswer.Over(OverReason.SessionChanged)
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
        if (!reason.endsWhatItActedOn && mayHaveApplied(op)) return
        if (op.kind.command is ControlCommand.EditQueued) store.markWithheld(grant, op.id, reason) else store.settle(grant, op.id)
        op.superseded = true
        if (op.dispatch == 0L && !op.mayHaveLeft) op.phase = ReceiptStatus.Withheld(reason)
      }
    }
  }

  private suspend fun reopen(op: Message): Reopened =
    when (op.phase) {
      is ReceiptStatus.Rejected -> {
        op.armed = true
        tryArmed(op)
      }
      ReceiptStatus.Failed, ReceiptStatus.NotSent -> {
        store.reopen(grant, op.id)
        op.resetAttempts()
        op.uploadTries = 0
        op.uploadAfter = 0
        op.phase = if (op.mayHaveLeft) ReceiptStatus.Uncertain else ReceiptStatus.Saved
        reopened(op, if (op.locals.isEmpty()) admit(op) else UPLOAD_FIRST)
      }
      else -> Reopened.Unknown
    }

  private suspend fun reopened(op: Message, answer: GateAnswer): Reopened {
    op.waitingOn = (answer as? GateAnswer.Wait)?.reason
    return when (answer) {
      GateAnswer.Go -> Reopened.Going
      is GateAnswer.Wait -> Reopened.Waiting
      is GateAnswer.Over -> {
        if (isWaiting(op)) over(op, answer.reason)
        Reopened.Over
      }
    }
  }

  private suspend fun tryArmed(op: Message): Reopened {
    val answer = admit(op)
    op.waitingOn = (answer as? GateAnswer.Wait)?.reason
    when (answer) {
      GateAnswer.Go -> {
        rekeyRefused(op)
        op.armed = false
        op.phase = ReceiptStatus.Saved
        return Reopened.Going
      }
      is GateAnswer.Wait -> return Reopened.Waiting
      is GateAnswer.Over -> {
        op.armed = false
        over(op, answer.reason)
        return Reopened.Over
      }
    }
  }

  private suspend fun resend(op: Control, session: Long): Reopened {
    when (op.phase) {
      ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.NotSent, is ReceiptStatus.Rejected -> Unit
      else -> return Reopened.Unknown
    }
    if (isHeld(op)) {
      if (!store.confirmControl(grant, op.id)) return Reopened.Unknown
      op.gen = owner.gen
    }
    op.checkedOn = session
    val answer = admit(op)
    op.waitingOn = (answer as? GateAnswer.Wait)?.reason
    when (answer) {
      GateAnswer.Go -> Unit
      is GateAnswer.Wait -> return Reopened.Waiting
      is GateAnswer.Over -> {
        over(op, answer.reason)
        return if (op.superseded) Reopened.Over else Reopened.Waiting
      }
    }
    if (op.phase is ReceiptStatus.Rejected) rekeyRefused(op)
    store.startAttempts(grant, listOf(op.id to op.attempts + 1), nowMs())
    return when (val left = leave(op)) {
      GateAnswer.Go -> {
        op.attempts++
        Reopened.Going
      }
      is GateAnswer.Wait -> {
        op.attempts++
        op.refunds = 1
        refundsDue = true
        Reopened.Waiting
      }
      is GateAnswer.Over -> {
        op.attempts++
        op.refunds = 1
        refundsDue = true
        over(op, left.reason)
        if (op.superseded) Reopened.Over else Reopened.Waiting
      }
    }
  }

  private suspend fun rekeyRefused(op: Sendable) {
    val commandId = newId()
    val payload = CommandWire.rekey(if (op is Message) withLocalImages(op) else op.payload, commandId)
    val order = store.requeue(grant, op.id, commandId, payload)
    if (op is Message) {
      op.order = order
      op.locals = CommandWire.localImages(payload)
    }
    op.resetAttempts()
    op.mayHaveLeft = false
    op.commandId = commandId
    op.payload = payload
  }

  /** A message the host refused goes again as a new command, so its images go again from this device and are checked anew. */
  private suspend fun withLocalImages(op: Message): String {
    val slot = ImageSlot.Sent(owner.env, op.kind.messageId)
    val sent = store.images(slot)
    if (sent.isEmpty()) return op.payload
    store.clearUploads(slot)
    return CommandWire.withLocals(op.payload, sent.map { AttachmentRef(ImageRules.WIRE_TYPE, it.id, it.name, it.mimeType, it.sizeBytes) })
  }

  private fun startUpload() {
    if (uploading != null || port == null) return
    val now = elapsedMs()
    val next = ops.values.filterIsInstance<Message>().filter { it.locals.isNotEmpty() && it.phase == ReceiptStatus.Saved && !it.expiredOn(session) && !isHeld(it) && it.uploadAfter <= now }.minByOrNull { it.order } ?: return
    val images = next.locals
    val job =
      sendScope.launch {
        val outcome = orReported(UploadOutcome.Later) { uploader.upload(next.thread, images) }
        post { uploaded(next.id, images, outcome) }
      }
    uploading = Upload(next.id, job)
  }

  private suspend fun uploaded(id: OperationId, images: List<String>, outcome: UploadOutcome) {
    if (uploading?.id == id) uploading = null
    val op = ops[id] as? Message ?: return
    if (op.locals != images || op.phase != ReceiptStatus.Saved || isHeld(op)) return
    when (outcome) {
      is UploadOutcome.Uploaded -> {
        val payload = CommandWire.withUploads(op.payload, outcome.refs)
        if (CommandWire.localImages(payload).isNotEmpty()) return uploadLater(op)
        if (!orReported(false) { store.uploaded(grant, op.id, payload) }) return uploadLater(op)
        op.payload = payload
        op.locals = emptyList()
        op.kind = OperationKind.Message(op.kind.messageId, op.kind.text, CommandWire.readMessage(payload, op.kind.shown.createdAtMs) ?: op.kind.shown)
        op.uploadTries = 0
        op.waitingOn = null
      }
      UploadOutcome.Later -> uploadLater(op)
      is UploadOutcome.Refused -> {
        if (!orReported(false) { store.refuseUpload(grant, op.id) }) return uploadLater(op)
        op.phase = ReceiptStatus.NotSent
        op.waitingOn = WaitReason.UploadFailed
      }
    }
  }

  private suspend fun uploadLater(op: Message) {
    if (op.uploadTries >= MAX_UPLOAD_RETRIES) {
      val recorded = orReported(false) { store.refuseUpload(grant, op.id) }
      op.phase = ReceiptStatus.NotSent
      op.waitingOn = if (recorded) WaitReason.UploadFailed else WaitReason.Storage
      return
    }
    op.uploadTries++
    val wait = minOf(MAX_UPLOAD_BACKOFF_MS, UPLOAD_BACKOFF_MS shl minOf(op.uploadTries - 1, 5))
    op.uploadAfter = elapsedMs() + wait
    sendScope.launch {
      delay(wait)
      post {}
    }
  }

  private suspend fun pump() {
    for (op in ops.values.filterIsInstance<Message>()) if (op.armed && !isHeld(op)) tryArmed(op)
    startUpload()
    val messages = ops.values.filterIsInstance<Message>().filterNot(::isHeld).sortedBy { it.order }
    val blocked = messages.filter { it.phase == ReceiptStatus.Sending }.mapTo(HashSet()) { it.thread }
    val starting = ArrayList<Message>()
    val uploads = mutableMapOf<ThreadId, WaitReason>()
    for (op in messages) {
      val waiting = uploads[op.thread]
      if (waiting != null && op.phase == ReceiptStatus.Saved) {
        op.waitingOn = waiting
        continue
      }
      if (op.locals.isNotEmpty()) {
        if (op.phase == ReceiptStatus.Saved) {
          if (port != null && op.expiredOn(session)) over(op, OverReason.SessionChanged) else op.waitingOn = WaitReason.Uploading
        }
        if (blocksThread(op)) {
          blocked += op.thread
          op.waitingOn?.let { if (op.thread !in uploads) uploads[op.thread] = it }
        }
        continue
      }
      if (op.thread in blocked) continue
      if (isWaiting(op)) {
        val answer = admit(op)
        op.waitingOn = (answer as? GateAnswer.Wait)?.reason
        when (answer) {
          GateAnswer.Go ->
            when {
              op.attempts < maxAttempts -> starting += op
              op.unresolvedSends.isEmpty() -> {
                store.markFailed(grant, op.id)
                op.phase = ReceiptStatus.Failed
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
      for (op in starting) op.waitingOn = WaitReason.Storage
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
      is Control -> op.phase == ReceiptStatus.Accepted || (op.superseded && op.phase != ReceiptStatus.Sending && op.kind.command !is ControlCommand.EditQueued)
      is StoredUnreadable -> false
    }

  private fun mayHaveApplied(op: Control): Boolean = op.phase !is ReceiptStatus.Rejected && (op.mayHaveLeft || op.unresolvedSends.isNotEmpty())

  private fun provablyNotApplied(op: Control): Boolean =
    when (val phase = op.phase) {
      ReceiptStatus.Sending -> false
      ReceiptStatus.NotSent -> !op.mayHaveLeft && op.unresolvedSends.isEmpty()
      is ReceiptStatus.Rejected, is ReceiptStatus.Withheld -> op.unresolvedSends.isEmpty()
      else -> op.superseded && phase != ReceiptStatus.Accepted && op.unresolvedSends.isEmpty()
    }

  private suspend fun refundProvenNonSends() {
    if (!refundsDue) return
    val refunding = ops.values.filterIsInstance<Sendable>().filter { it.refunds > 0 }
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
        refund.neverLeft && op.phase == ReceiptStatus.Uncertain -> op.phase = if (op is Control) ReceiptStatus.NotSent else ReceiptStatus.Saved
      }
    }
  }

  private suspend fun finished(id: OperationId, token: Long, from: CommandPort, outcome: DispatchOutcome) {
    if ((outcome == DispatchOutcome.NotSent || outcome == DispatchOutcome.SessionLost) && port === from) {
      port = null
      session = NO_SESSION
    }
    val op = ops[id] ?: return
    if (op is Sendable && op.unresolvedSends.remove(token)) {
      if (outcome == DispatchOutcome.NotSent) {
        op.refunds++
        refundsDue = true
      } else {
        op.mayHaveLeft = true
      }
    }
    if (op.dispatch != token || !takesReply(op.phase, outcome)) return
    when (outcome) {
      is DispatchOutcome.Accepted -> recorded(op, ReceiptStatus.Accepted) {
        store.settle(grant, id)
        if (op is Control) op.acceptedAt = outcome.sequence
      }
      is DispatchOutcome.Refused ->
        recorded(op, ReceiptStatus.Rejected(outcome.reason, outcome.code)) {
          store.markRejected(grant, id, ReceiptStatus.Rejected(outcome.reason, outcome.code).stored())
          if (op is Control) op.mayHaveLeft = false
        }
      is DispatchOutcome.Ambiguous -> recorded(op, ReceiptStatus.Failed) { store.markFailed(grant, id) }
      DispatchOutcome.NotSent -> op.phase = if (op is Control && !op.mayHaveLeft && op.unresolvedSends.isEmpty()) ReceiptStatus.NotSent else ReceiptStatus.Uncertain
      DispatchOutcome.SessionLost, DispatchOutcome.NoReply -> op.phase = ReceiptStatus.Uncertain
    }
  }

  private suspend inline fun recorded(op: Op, phase: ReceiptStatus.Progress, write: () -> Unit) {
    try {
      write()
      op.phase = phase
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      op.phase = ReceiptStatus.Uncertain
      onError(failure)
    }
  }

  private fun takesReply(phase: ReceiptStatus.Progress, outcome: DispatchOutcome): Boolean =
    phase == ReceiptStatus.Sending || phase == ReceiptStatus.Uncertain || (phase is ReceiptStatus.Unconfirmed && (outcome is DispatchOutcome.Accepted || outcome is DispatchOutcome.Refused))

  private fun isWaiting(op: Message): Boolean = op.phase == ReceiptStatus.Saved || op.phase == ReceiptStatus.Uncertain

  private fun blocksThread(op: Op): Boolean =
    op is Message && !isHeld(op) && (op.armed || isWaiting(op) || op.phase == ReceiptStatus.Sending || op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent)

  private fun isOver(phase: ReceiptStatus.Progress): Boolean = phase is ReceiptStatus.Withheld || phase is ReceiptStatus.Unconfirmed

  private fun awaitsTap(op: Message): Boolean = op.phase == ReceiptStatus.Failed || op.phase == ReceiptStatus.NotSent || op.phase is ReceiptStatus.Rejected

  private fun isHeld(op: Op): Boolean =
    when (op) {
      is Message -> op.gen < owner.gen && op.phase != ReceiptStatus.Accepted && op.phase != ReceiptStatus.Echoed
      is StoredUnreadable -> true
      is Control -> op.gen < owner.gen && !op.superseded && op.phase != ReceiptStatus.Accepted
    }

  private fun restore(row: StoredOperation): Op =
    when (val kind = row.kind) {
      is OperationKind.Message ->
        Message(row, kind, mayHaveLeft = row.firstSentAtMs != null || row.attempts > 0, pausedSeen = emptySet()).also { op ->
          if (row.uploadRefused) op.waitingOn = WaitReason.UploadFailed
        }
      is OperationKind.Control, OperationKind.UnreadableControl -> restoreControl(row) ?: StoredUnreadable(row)
    }

  private fun restoreControl(row: StoredOperation): Control? {
    if (!row.isControl || row.unreadable != null) return null
    val command = CommandWire.readControl(row.payload, row.commandId, row.shown)?.takeIf { it.thread == row.thread } ?: return null
    val shown = if (command is ControlCommand.Stop || command is ControlCommand.SendQueued) null else row.shown?.let { blob -> runCatching { ModelBlobs.shown.decode(blob) }.getOrNull() }
    val mayHaveLeft = row.firstSentAtMs != null || row.attempts > 0
    val phase =
      when (val status = row.status) {
        ReceiptStatus.Saved -> ReceiptStatus.NotSent
        else -> status
      }
    val decidesOnACard = command is ControlCommand.Respond || command is ControlCommand.Answer || command is ControlCommand.Dismiss
    return Control(row.id, command, row.commandId, row.payload, shown, NO_SESSION, phase, row.attempts, mayHaveLeft, row.gen, lostItsCard = decidesOnACard && shown == null)
  }

  private fun publish() {
    val next = LinkedHashMap<OperationId, Receipt>(ops.size)
    for (op in ops.values) {
      val isHeld = isHeld(op) && !isOver(op.phase)
      next[op.id] = Receipt(op.id, op.thread, op.kind, if (isHeld) ReceiptStatus.Held(holdReason(op), op.phase) else op.phase, if (isHeld) null else op.waitingOn, op.dispatch, armed = !isHeld && op is Message && op.armed, acceptedAt = (op as? Control)?.acceptedAt ?: Seq.None)
    }
    if (next != _receipts.value) _receipts.value = next
    var waiting: HashSet<ThreadId>? = null
    for (op in ops.values) if (op is Message && (op.target != null || op.departure.pausedSeen != null) && (isWaiting(op) || op.armed) && !isHeld(op)) (waiting ?: HashSet<ThreadId>().also { waiting = it }).add(op.thread)
    val awaited = waiting ?: emptySet()
    if (awaited != _awaited.value) _awaited.value = awaited
  }

  private fun holdReason(op: Op): HoldReason = if (op is StoredUnreadable) HoldReason.Unreadable else HoldReason.OlderGrant

  private fun post(task: suspend () -> Unit) {
    inbox.trySend(Task(task, null))
  }

  private fun <T> ask(block: suspend () -> T): Deferred<T> {
    val result = CompletableDeferred<T>()
    if (inbox.trySend(Task({ result.completeWith(runCatching { block() }) }, result)).isFailure) result.completeExceptionally(stopReason(null))
    return result
  }
}
