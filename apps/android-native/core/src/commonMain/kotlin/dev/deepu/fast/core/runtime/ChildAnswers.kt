package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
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
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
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
import kotlinx.coroutines.withTimeoutOrNull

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

/** An answer the user gave to [request] of [child] on [parent]'s screen, and what became of it. */
@ConsistentCopyVisibility
data class ChildAnswer internal constructor(
  val parent: ThreadRef,
  val child: AskingChild,
  val request: RuntimeRequestId,
  val operation: OperationModel,
  internal val ticket: OperationId,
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
    lease.submit(answer.operation.id, ThreadIntent.Retry(answer.operation)).invokeOnCompletion { lease.release() }
  }

  fun dismiss(answer: ChildAnswer) {
    drop(answer.ticket)
    if (answer.operation.canDiscard && answer.operation.phase != OperationPhase.Refused) engineOf(answer.child.ref.environmentId)?.discard(answer.operation)
  }

  fun forget(env: EnvironmentId) = book.update { held -> held.filter { it.child.ref.environmentId != env } }

  @OptIn(ExperimentalAtomicApi::class)
  private inner class Requests(private val parent: ThreadRef, private val child: AskingChild, private val engine: EnvironmentEngine, private val lease: ThreadLease) : ChildRequests {
    private val open = AtomicBoolean(true)

    override val ref: ThreadRef = child.ref

    override val model: StateFlow<ThreadModel>
      get() = lease.model

    override fun respond(choice: ApprovalChoice, feedback: String?) {
      if (!open.load()) return
      val follow = engine.open(ref.threadId) ?: return
      val ticket = OperationId(newId())
      val decision = DecisionSummary.Respond(choice.kind, choice.label, feedback?.trim()?.ifEmpty { null })
      val answer = ChildAnswer(parent, child, choice.request, Operations.submitting(ticket, ActionKind.Respond).copy(decision = decision), ticket)
      book.update { held -> (held.filter { it.child.ref != ref || it.request != choice.request } + answer).takeLast(MAX_ANSWERS) }
      val reply = follow.submit(ticket, choice.intent(feedback))
      scope.launch { settle(answer, reply, engine, follow) }.invokeOnCompletion { follow.release() }
    }

    override fun retry(operation: OperationModel) {
      if (open.load() && operation.canRetry) lease.submit(operation.id, ThreadIntent.Retry(operation))
    }

    override fun discard(operation: OperationModel) {
      if (open.load() && operation.canDiscard) lease.submit(operation.id, ThreadIntent.Discard(operation))
    }

    override fun close() {
      if (open.exchange(false)) lease.release()
    }
  }

  private suspend fun settle(answer: ChildAnswer, reply: Deferred<IntentResult>, engine: EnvironmentEngine, lease: ThreadLease) {
    fun refused(refusal: Refusal) = say(answer.ticket, Operations.refused(answer.ticket, ActionKind.Respond, refusal).copy(decision = answer.operation.decision))
    val result =
      try {
        reply.await()
      } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
      } catch (_: Exception) {
        null
      }
    when (result) {
      null -> refused(Refusal.Storage)
      is IntentResult.Refused -> refused(result.reason)
      is IntentResult.Issued -> follow(answer.ticket, result.operation, engine, lease)
      else -> refused(Refusal.NotCurrent)
    }
  }

  private suspend fun follow(ticket: OperationId, operation: OperationId, engine: EnvironmentEngine, lease: ThreadLease) {
    if (withTimeoutOrNull(RECEIPT_WAIT_MS) { engine.receipts.first { operation in it } } == null) return drop(ticket)
    val receipt = engine.receipts.map { it[operation] }.distinctUntilChanged()
    val outcome = lease.view.map { it.controls[operation] }.distinctUntilChanged()
    val kept = book.map { held -> held.any { it.ticket == ticket } }.distinctUntilChanged()
    combine(receipt, outcome, kept) { now, known, isKept -> if (isKept) now?.let { Operations.describe(it, known) } else null }.first { now ->
      if (now == null || now.phase == OperationPhase.Sent) {
        drop(ticket)
        true
      } else {
        say(ticket, now)
        now.isFinal
      }
    }
  }

  private val OperationModel.isFinal: Boolean
    get() = phase == OperationPhase.Over || (phase == OperationPhase.NoReply && canDiscard)

  private fun say(ticket: OperationId, operation: OperationModel) = book.update { held -> held.map { if (it.ticket == ticket) it.copy(operation = operation) else it } }

  private fun drop(ticket: OperationId) = book.update { held -> held.filter { it.ticket != ticket } }

  private companion object {
    const val MAX_ANSWERS = 8
    const val RECEIPT_WAIT_MS = 10_000L
  }
}
