package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadIntents
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Operations
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.derive.RequestCards
import dev.deepu.fast.core.present.mayHaveLanded
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A hidden child's requests, held open on its parent's screen. It takes no draft from the child's own screen and marks nothing read. */
interface ChildRequests {
  val ref: ThreadRef

  /** The child as its own screen shows it. */
  val model: StateFlow<ThreadModel>

  /** Answers against the child's request as it is now. What becomes of the answer shows in [T3Core.childAnswers], also after [close]. */
  fun respond(choice: ApprovalChoice, feedback: String? = null)

  fun retry(operation: OperationModel)

  fun discard(operation: OperationModel)

  /** Idempotent. After it every method is a no-op. */
  fun close()
}

/** An answer the user gave to a request of [child] on [parent]'s screen, and what became of it. It stays until it went through or the user dismisses it. */
@ConsistentCopyVisibility
data class ChildAnswer internal constructor(
  val parent: ThreadRef,
  val child: AskingChild,
  val operation: OperationModel,
  internal val ticket: OperationId,
  internal val given: OperationKind.Control?,
  internal val isWatched: Boolean = true,
) {
  /** False while it is simply on its way. */
  val needsSaying: Boolean
    get() = operation.phase != OperationPhase.Sending && operation.phase != OperationPhase.Sent
}

internal fun ApprovalChoice.intent(feedback: String?) = ThreadIntent.Respond(request, shown, RequestCards.decisionOf(kind), feedback, holder)

internal class ChildAnswers(private val scope: CoroutineScope, private val newId: () -> String, private val engineOf: (EnvironmentId) -> EnvironmentEngine?) {
  private val book = MutableStateFlow<List<ChildAnswer>>(emptyList())

  val answers: StateFlow<List<ChildAnswer>> = book.asStateFlow()

  fun open(parent: ThreadRef, child: AskingChild): ChildRequests? {
    val engine = engineOf(child.ref.environmentId) ?: return null
    return Requests(parent, child, engine, engine.open(child.ref.threadId) ?: return null)
  }

  fun retry(answer: ChildAnswer) {
    if (!answer.operation.canRetry) return
    val lease = engineOf(answer.child.ref.environmentId)?.open(answer.child.ref.threadId) ?: return
    retry(answer.ticket, answer.operation, lease).invokeOnCompletion { lease.release() }
  }

  fun dismiss(answer: ChildAnswer) {
    drop(answer.ticket)
    if (answer.operation.canDiscard && answer.operation.phase != OperationPhase.Refused) engineOf(answer.child.ref.environmentId)?.discard(answer.operation)
  }

  /** [env]'s engine is gone, so nothing more is learned about the answers it carried. */
  fun hostGone(env: EnvironmentId) = book.update { held -> held.map { if (it.child.ref.environmentId == env) it.unwatched() else it } }

  fun clear() = book.update { emptyList() }

  @OptIn(ExperimentalAtomicApi::class)
  private inner class Requests(private val parent: ThreadRef, private val child: AskingChild, private val engine: EnvironmentEngine, private val lease: ThreadLease) : ChildRequests {
    private val open = AtomicBoolean(true)

    override val ref: ThreadRef = child.ref

    override val model: StateFlow<ThreadModel>
      get() = lease.model

    override fun respond(choice: ApprovalChoice, feedback: String?) {
      if (!open.load()) return
      val ticket = OperationId(newId())
      val intent = choice.intent(feedback)
      val decision = DecisionSummary.Respond(choice.kind, choice.label, feedback?.trim()?.ifEmpty { null })
      val given = OperationKind.Control(checkNotNull(ThreadIntents.command(intent, ref.threadId)), intent.shown)
      submit(ChildAnswer(parent, child, Operations.submitting(ticket, ActionKind.Respond).copy(decision = decision), ticket, given), ticket, intent, choice.holder?.id)
    }

    override fun retry(operation: OperationModel) {
      if (!open.load() || !operation.canRetry) return
      val known = book.value.firstOrNull { it.isWatched && it.child.ref == ref && it.operation.id == operation.id }
      if (known != null) {
        retry(known.ticket, operation, lease)
        return
      }
      val sending = Operations.submitting(operation.id, operation.kind).copy(decision = operation.decision)
      val given = engine.receipts.value[operation.id]?.kind as? OperationKind.Control
      submit(ChildAnswer(parent, child, sending, OperationId(newId()), given), operation.id, ThreadIntent.Retry(operation), operation.id)
    }

    private fun submit(answer: ChildAnswer, operation: OperationId, intent: ThreadIntent, holder: OperationId?) {
      book.update { it + answer }
      val follow = engine.open(ref.threadId) ?: return refuse(answer, Refusal.Unpaired)
      val reply = follow.submit(operation, intent)
      scope.launch { settle(answer, reply, holder, engine, follow) }.invokeOnCompletion { follow.release() }
    }

    override fun discard(operation: OperationModel) {
      if (open.load() && operation.canDiscard) lease.submit(operation.id, ThreadIntent.Discard(operation))
    }

    override fun close() {
      if (open.exchange(false)) lease.release()
    }
  }

  private fun retry(ticket: OperationId, operation: OperationModel, lease: ThreadLease): Job {
    val reply = lease.submit(operation.id, ThreadIntent.Retry(operation))
    return scope.launch { if (reply.resultOrNull() == null) say(ticket, operation.copy(phase = OperationPhase.Refused, refusal = Refusal.Storage)) }
  }

  private suspend fun settle(answer: ChildAnswer, reply: Deferred<IntentResult>, holder: OperationId?, engine: EnvironmentEngine, lease: ThreadLease) = coroutineScope {
    val patience = launch {
      delay(RECEIPT_WAIT_MS)
      say(answer.ticket, unconfirmed(answer.operation))
    }
    fun refused(refusal: Refusal) {
      patience.cancel()
      refuse(answer, refusal)
    }
    when (val result = reply.resultOrNull()) {
      null -> refused(Refusal.Storage)
      is IntentResult.Refused -> refused(result.reason)
      is IntentResult.Issued -> follow(answer, result.operation, patience, engine, lease)
      is IntentResult.Retried -> follow(answer, checkNotNull(holder), patience, engine, lease)
      is IntentResult.Sent, IntentResult.UnknownOperation -> refused(Refusal.NotCurrent)
    }
    patience.cancel()
  }

  private suspend fun Deferred<IntentResult>.resultOrNull(): IntentResult? =
    try {
      await()
    } catch (_: CancellationException) {
      currentCoroutineContext().ensureActive()
      null
    } catch (_: Exception) {
      null
    }

  /** Says what becomes of [operation], which is [answer]'s own only if it carries the same decision on the same card. */
  private suspend fun follow(answer: ChildAnswer, operation: OperationId, patience: Job, engine: EnvironmentEngine, lease: ThreadLease) {
    val ticket = answer.ticket
    if (operation == ticket) replaceOlder(answer)
    val earlier = book.value.firstOrNull { it.isWatched && it.ticket != ticket && it.operation.id == operation }
    if (earlier != null) return if (earlier.given == answer.given) drop(ticket) else refuse(answer, Refusal.EarlierAnswer)
    val receipt = engine.receipts.map { it[operation] }.distinctUntilChanged()
    val child = lease.view.map { it.controls[operation] to (it.freshness == Freshness.Forbidden) }.distinctUntilChanged()
    val watched = book.map { held -> held.any { it.ticket == ticket && it.isWatched } }.distinctUntilChanged()
    var heard = false
    combine(receipt, child, watched, ::Triple).first { (now, seen, isWatched) ->
      val (outcome, isLost) = seen
      when {
        !isWatched -> true
        now == null -> heard.also { if (it) drop(ticket) }
        answer.given != null && now.kind != answer.given -> {
          patience.cancel()
          refuse(answer, Refusal.EarlierAnswer)
          true
        }
        else -> {
          patience.cancel()
          if (!heard) claim(ticket, operation)
          heard = true
          val known = Operations.describe(now, outcome)
          when {
            known == null || known.phase == OperationPhase.Sent -> true.also { drop(ticket) }
            isLost && !known.isFinal && known.phase != OperationPhase.Sending -> true.also { change(ticket) { it.copy(operation = known).unwatched() } }
            else -> known.isFinal.also { say(ticket, known) }
          }
        }
      }
    }
  }

  private val OperationModel.isFinal: Boolean
    get() = phase == OperationPhase.Over || (phase == OperationPhase.NoReply && canDiscard)

  private fun ChildAnswer.answersSameRequest(other: ChildAnswer): Boolean =
    child.ref == other.child.ref && other.given != null && (given?.command as? ControlCommand.Respond)?.request == (other.given.command as? ControlCommand.Respond)?.request

  private fun unconfirmed(operation: OperationModel) =
    operation.copy(phase = OperationPhase.NoReply, waitingOn = null, refusal = null, hostMessage = null, canRetry = false, canDiscard = false)

  private fun ChildAnswer.unwatched(): ChildAnswer =
    if (!isWatched) this
    else copy(operation = if (operation.mayHaveLanded) unconfirmed(operation) else operation.copy(canRetry = false, canDiscard = false), isWatched = false)

  /** [answer] was saved as an answer of its own, so what was said of earlier ones to the same request no longer matters. */
  private fun replaceOlder(answer: ChildAnswer) =
    book.update { held ->
      val at = held.indexOfFirst { it.ticket == answer.ticket }
      held.filterIndexed { index, it -> index >= at || !it.answersSameRequest(answer) }
    }

  /** From here [ticket] speaks for [operation], and no older line does. */
  private fun claim(ticket: OperationId, operation: OperationId) =
    book.update { held -> held.filter { it.ticket == ticket || it.operation.id != operation } }

  private fun refuse(answer: ChildAnswer, refusal: Refusal) {
    val refused = Operations.refused(answer.ticket, ActionKind.Respond, refusal).copy(decision = answer.operation.decision)
    book.update { held ->
      held.mapNotNull {
        when {
          !it.isWatched -> it
          it.ticket == answer.ticket -> it.copy(operation = refused)
          it.given == answer.given && it.child.ref == answer.child.ref && it.operation.phase == OperationPhase.Refused && it.operation.refusal == refusal -> null
          else -> it
        }
      }
    }
  }

  private fun say(ticket: OperationId, operation: OperationModel) = change(ticket) { it.copy(operation = operation) }

  private fun change(ticket: OperationId, to: (ChildAnswer) -> ChildAnswer) = book.update { held -> held.map { if (it.ticket == ticket && it.isWatched) to(it) else it } }

  private fun drop(ticket: OperationId) = book.update { held -> held.filter { it.ticket != ticket } }

  private companion object {
    const val RECEIPT_WAIT_MS = 10_000L
  }
}
