package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.OperationKind
import dev.deepu.fast.core.persist.OperationOrigin
import dev.deepu.fast.core.persist.StoredOperation
import dev.deepu.fast.core.persist.StoredStatus
import dev.deepu.fast.core.persist.SubmitResult
import dev.deepu.fast.core.persist.UserStore
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class HoldReason { OlderGrant, Imported }

/** The local outcome of one operation. Separate from what the thread shows: [Accepted] is the host's reply, [Echoed] is the thread showing the message. */
sealed interface ReceiptStatus {
  /** Committed on this device; waiting for a connection or for an earlier message in the thread. */
  data object Saved : ReceiptStatus

  data object Sending : ReceiptStatus

  /** The reply was lost. A message goes again with the same id and payload; a control waits for the user. */
  data object Uncertain : ReceiptStatus

  data object Accepted : ReceiptStatus

  data object Echoed : ReceiptStatus

  /** The outcome stayed unknown. Retry sends the same command again. */
  data object Failed : ReceiptStatus

  /** The host proved it refused the command. Retry sends a new one. */
  data class Rejected(val reason: String) : ReceiptStatus

  /** A control issued with no live session. Nothing went out. */
  data object NotSent : ReceiptStatus

  /** Submitted under another grant or imported from the old app. It goes only after the user confirms. */
  data class Held(val reason: HoldReason) : ReceiptStatus
}

data class Receipt(val id: OperationId, val thread: ThreadId, val messageId: String?, val draftRevision: Long?, val text: String?, val status: ReceiptStatus)

sealed interface SendResult {
  data class Submitted(val id: OperationId) : SendResult

  /** A second tap on a revision already submitted. [id] is the first submission. */
  data class Duplicate(val id: OperationId) : SendResult

  data object Stale : SendResult

  data object NotRegistered : SendResult
}

/**
 * One environment's outbox. Messages are durable: each is stored with its exact payload before its
 * first send, sent in order per thread, and resent with the same command id while the outcome is
 * unknown. Controls (stop and decisions) skip that order, live in memory, and are sent only on the
 * session they were issued on; the only stored controls are decisions imported from the old app,
 * held until confirmed. All state is confined to one coroutine; network calls run beside it
 * and report back, so nothing waits on the network while holding state.
 */
@OptIn(ExperimentalUuidApi::class)
class Outbox(
  private val env: EnvironmentId,
  private val store: UserStore,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val newId: () -> String = { Uuid.random().toString() },
  private val maxAttempts: Int = 3,
  private val onError: (Throwable) -> Unit = {},
) {
  private enum class Phase { Saved, Sending, Uncertain, Accepted, Echoed, Failed, Rejected, NotSent }

  private class Op(
    val id: OperationId,
    val thread: ThreadId,
    val isMessage: Boolean,
    val stored: Boolean,
    val messageId: String?,
    val draftRevision: Long?,
    val text: String?,
    val origin: OperationOrigin,
    var commandId: String,
    var payload: String,
    var gen: Long,
    var order: Long,
    var phase: Phase,
    var attempts: Int,
    var rejection: String = "",
  )

  private val inbox = Channel<suspend () -> Unit>(Channel.UNLIMITED)
  private val ops = LinkedHashMap<OperationId, Op>()
  private val _receipts = MutableStateFlow<Map<OperationId, Receipt>>(emptyMap())
  val receipts: StateFlow<Map<OperationId, Receipt>> = _receipts.asStateFlow()
  private var port: CommandPort? = null
  private var gen = 0L
  private var controlOrder = 0L

  private val actor =
    scope.launch {
      for (task in inbox) {
        try {
          task()
          pump()
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          onError(failure)
        }
        publish()
      }
    }

  /** Loads stored messages. A send interrupted by process death counts as uncertain. */
  suspend fun load() =
    onActor {
      gen = store.registration(env)?.owner?.gen ?: 0L
      for (stored in store.operations(env)) ops.getOrPut(stored.id) { op(stored) }
    }

  suspend fun send(command: MessageCommand, draftRevision: Long): SendResult =
    onActor {
      val id = OperationId(newId())
      val commandId = newId()
      val messageId = newId()
      val payload = CommandWire.message(command, commandId, messageId)
      when (val result = store.submit(NewSubmission(id, env, command.thread, messageId, draftRevision, commandId, payload, nowMs()))) {
        is SubmitResult.Created -> {
          ops[id] = op(result.operation, text = command.text)
          SendResult.Submitted(id)
        }
        is SubmitResult.Duplicate -> SendResult.Duplicate(result.id)
        SubmitResult.Stale -> SendResult.Stale
        SubmitResult.NotRegistered -> SendResult.NotRegistered
      }
    }

  suspend fun control(command: ControlCommand): OperationId =
    onActor {
      val id = OperationId(newId())
      val commandId = newId()
      ops[id] = Op(id, command.thread, false, false, null, null, null, OperationOrigin.Native, commandId, CommandWire.control(command, commandId), gen, ++controlOrder, if (port == null) Phase.NotSent else Phase.Saved, 0)
      id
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
      for (op in ops.values) if (op.phase == Phase.Sending) op.phase = Phase.Uncertain
    }

  /**
   * One tap. An unknown outcome is sent again as the same command; a proven refusal becomes a new
   * command. Returns false when the operation is not waiting for the user.
   */
  suspend fun retry(id: OperationId): Boolean =
    onActor {
      val op = ops[id] ?: return@onActor false
      if (!awaitsUser(op)) return@onActor false
      requeue(op)
      true
    }

  /** Sends a held operation under the current grant, at the back of its thread's queue. */
  suspend fun confirm(id: OperationId): Boolean =
    onActor {
      val op = ops[id] ?: return@onActor false
      if (!isHeld(op)) return@onActor false
      val confirmed = store.confirm(id, gen) ?: return@onActor false
      op.gen = confirmed.gen
      op.order = confirmed.order
      if (needsTap(op)) requeue(op)
      true
    }

  /** Stops tracking an operation that is not on the wire. A message already sent may still appear in the thread. */
  suspend fun discard(id: OperationId): Boolean =
    onActor {
      val op = ops[id] ?: return@onActor false
      if (op.phase == Phase.Sending) return@onActor false
      if (op.stored) store.delete(id)
      ops.remove(id)
      true
    }

  /** The thread shows [messageId]. Terminal: later replies about it are ignored. */
  fun echoed(thread: ThreadId, messageId: String) =
    post {
      val op = ops.values.firstOrNull { it.isMessage && it.thread == thread && it.messageId == messageId } ?: return@post
      if (op.phase == Phase.Echoed) return@post
      if (op.phase != Phase.Accepted) store.delete(op.id)
      op.phase = Phase.Echoed
    }

  /** Drops settled receipts of a thread that left residency. */
  fun forget(thread: ThreadId) =
    post { ops.values.removeAll { it.thread == thread && (it.phase == Phase.Echoed || (!it.isMessage && it.phase == Phase.Accepted)) } }

  suspend fun close() {
    inbox.close()
    actor.join()
  }

  private suspend fun requeue(op: Op) {
    if (op.phase == Phase.Rejected) {
      val commandId = newId()
      val payload = CommandWire.rekey(op.payload, commandId)
      if (op.stored) store.rekey(op.id, commandId, payload)
      op.commandId = commandId
      op.payload = payload
    } else if (op.stored) store.setStatus(op.id, StoredStatus.Pending, attempts = 0)
    op.attempts = 0
    op.phase = if (!op.isMessage && port == null) Phase.NotSent else Phase.Saved
  }

  private suspend fun pump() {
    val port = port ?: return
    val blocked = HashSet<ThreadId>()
    for (op in ops.values.sortedBy { it.order }) {
      if (isHeld(op)) continue
      if (!op.isMessage) {
        if (op.phase == Phase.Saved) start(op, port)
        continue
      }
      if (op.thread in blocked) continue
      when (op.phase) {
        Phase.Saved, Phase.Uncertain -> {
          start(op, port)
          blocked += op.thread
        }
        Phase.Sending, Phase.Failed -> blocked += op.thread
        Phase.Accepted, Phase.Echoed, Phase.Rejected, Phase.NotSent -> Unit
      }
    }
  }

  private suspend fun start(op: Op, port: CommandPort) {
    val attempt = op.attempts + 1
    if (op.stored) store.recordAttempt(op.id, attempt, nowMs())
    op.attempts = attempt
    op.phase = Phase.Sending
    val payload = op.payload
    scope.launch {
      val outcome = port.dispatch(payload)
      post { finished(op.id, attempt, payload, outcome) }
    }
  }

  private suspend fun finished(id: OperationId, attempt: Int, payload: String, outcome: DispatchOutcome) {
    val op = ops[id] ?: return
    if (op.attempts != attempt || op.payload != payload || (op.phase != Phase.Sending && op.phase != Phase.Uncertain)) return
    op.phase =
      when (outcome) {
        DispatchOutcome.Accepted -> Phase.Accepted
        DispatchOutcome.Unknown -> if (op.isMessage && attempt >= maxAttempts) Phase.Failed else Phase.Uncertain
        is DispatchOutcome.Ambiguous -> Phase.Failed
        is DispatchOutcome.Refused -> Phase.Rejected.also { op.rejection = outcome.reason }
      }
    if (!op.stored) return
    when (op.phase) {
      Phase.Accepted -> store.delete(id)
      Phase.Failed -> store.setStatus(id, StoredStatus.Failed)
      Phase.Rejected -> store.setStatus(id, StoredStatus.Rejected)
      else -> Unit
    }
  }

  private fun awaitsUser(op: Op): Boolean = needsTap(op) && !isHeld(op)

  private fun needsTap(op: Op): Boolean =
    when (op.phase) {
      Phase.Failed, Phase.Rejected, Phase.NotSent -> true
      Phase.Uncertain -> !op.isMessage
      else -> false
    }

  private fun isHeld(op: Op): Boolean = op.stored && op.gen < gen && op.phase != Phase.Accepted && op.phase != Phase.Echoed

  private fun op(stored: StoredOperation, text: String? = CommandWire.text(stored.payload)) =
    Op(
      id = stored.id,
      thread = stored.thread,
      isMessage = stored.kind == OperationKind.Message,
      stored = true,
      messageId = stored.messageId,
      draftRevision = stored.draftRevision,
      text = text,
      origin = stored.origin,
      commandId = stored.commandId,
      payload = stored.payload,
      gen = stored.gen,
      order = stored.order,
      phase =
        when (stored.status) {
          StoredStatus.Pending -> if (stored.attempts > 0) Phase.Uncertain else Phase.Saved
          StoredStatus.Failed -> Phase.Failed
          StoredStatus.Rejected -> Phase.Rejected
        },
      attempts = stored.attempts,
    )

  private fun publish() {
    val next = LinkedHashMap<OperationId, Receipt>(ops.size)
    for (op in ops.values) next[op.id] = Receipt(op.id, op.thread, op.messageId, op.draftRevision, op.text, status(op))
    if (next != _receipts.value) _receipts.value = next
  }

  private fun status(op: Op): ReceiptStatus =
    if (isHeld(op)) ReceiptStatus.Held(if (op.origin == OperationOrigin.Legacy) HoldReason.Imported else HoldReason.OlderGrant)
    else
      when (op.phase) {
        Phase.Saved -> ReceiptStatus.Saved
        Phase.Sending -> ReceiptStatus.Sending
        Phase.Uncertain -> ReceiptStatus.Uncertain
        Phase.Accepted -> ReceiptStatus.Accepted
        Phase.Echoed -> ReceiptStatus.Echoed
        Phase.Failed -> ReceiptStatus.Failed
        Phase.Rejected -> ReceiptStatus.Rejected(op.rejection)
        Phase.NotSent -> ReceiptStatus.NotSent
      }

  private fun post(task: suspend () -> Unit) {
    inbox.trySend(task)
  }

  private suspend fun <T> onActor(block: suspend () -> T): T {
    val result = CompletableDeferred<T>()
    inbox.send { result.completeWith(runCatching { block() }) }
    return result.await()
  }
}
