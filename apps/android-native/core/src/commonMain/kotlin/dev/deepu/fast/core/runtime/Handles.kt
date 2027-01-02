package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.ItemBodies
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.Reopened
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.picker.reserveTurn
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.WorkEntry
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalAtomicApi::class)
internal class LiveHandle(
  override val ref: ThreadRef,
  private val lease: ThreadLease,
  bind: DraftSlot.Bind,
  private val grant: GrantLease,
  private val newId: () -> String,
  private val pictures: ImageService? = null,
  private val takesImages: () -> Boolean = { false },
  private val bodies: ItemBodies? = null,
  private val edits: QueuedEdits,
  private val receipts: StateFlow<Map<OperationId, Receipt>>,
) : ThreadHandle {
  private val open = AtomicBoolean(true)
  private val slot = bind.slot
  private val bind by lazy { slot.activate(bind.id) }

  private val engineLive: Boolean
    get() = open.load() && grant.isCurrent

  override val model: StateFlow<ThreadModel>
    get() = lease.model

  override val hasOutgoingTurn: Boolean
    get() = slot.hasReservedTurn || receipts.value.values.any {
      it.thread == ref.threadId && it.kind is OperationKind.Message && it.status != ReceiptStatus.Accepted && it.status != ReceiptStatus.Echoed
    }

  override val unclaimed: StateFlow<Int>
    get() = slot.unclaimed

  private val composer = ImageSlot.Composer(ref.environmentId, ref.threadId)

  private val held = pictures?.open(composer)

  override val images: StateFlow<HeldImages> = held?.images ?: NO_IMAGES

  override fun attach(images: List<ImageSource>): Deferred<Intake> = pictures?.take(images) { composer.takeIf { grant.isCurrent } } ?: notTaken(images)

  override fun detach(id: String) {
    pictures?.detach(composer, id, ::engineLive)
  }

  override fun retryImages() {
    held?.retry()
  }

  override fun send(text: String, shown: ComposerModel, images: List<LocalImage>, offer: SendOffer, keepsDraft: Boolean): OperationId? {
    if (!engineLive || (text.isBlank() && images.isEmpty()) || offer !in shown.offers || text.length > CommandWire.MAX_TEXT_CHARS) return null
    val mode =
      when (offer) {
        SendOffer.Send -> SendMode.Auto
        SendOffer.Steer -> SendMode.SteerNow
        SendOffer.Queue -> SendMode.Queue
        SendOffer.Redirect, SendOffer.Answer, SendOffer.Unavailable -> return null
      }
    return reserve(text, shown, images, mode, keepsDraft)
  }

  override suspend fun redirect(text: String, shown: ComposerModel, card: ApprovalCard, images: List<LocalImage>, unchanged: () -> Boolean): Boolean {
    if (card !in shown.redirects || text.length > CommandWire.MAX_TEXT_CHARS || text.isBlank() && images.isEmpty()) return false
    if (images.isNotEmpty() && (card.takesFeedback || !takesImages() || !ImageRules.fitsOneMessage(images))) return false
    val run = model.value.stop?.run ?: return false
    val session = lease.view.value.currentOn
    fun ready(): Boolean {
      if (!engineLive || !slot.owns(bind) || !unchanged() || this.images.value.images != images || this.images.value.preparing != 0) return false
      val view = lease.view.value
      val state = view.state ?: return false
      if (view.freshness != Freshness.Current || view.currentOn != session || state.runs[run.value]?.status?.isExecuting != true || model.value.stop?.isUnderWay != false) return false
      return !state.requests.any { request ->
        request.status == RequestStatus.Pending && request.capability is ResponseCapability.Live && shown.redirects.none { it.request == request.id }
      }
    }
    for (approval in if (card.takesFeedback) listOf(card) else shown.redirects) {
      if (!ready()) return false
      val decline = approval.choices.firstOrNull { it.kind == ChoiceKind.Decline } ?: return false
      val intent = decline.intent(if (card.takesFeedback) text.trim() else null)
      if (decision(OperationId(newId()), intent, intent.seen) != ReceiptStatus.Accepted) return false
    }
    if (card.takesFeedback) return true
    withTimeoutOrNull(60_000) {
      lease.view.first { view ->
        !ready() || shown.redirects.none { view.state?.requests?.get(it.request.value)?.status == RequestStatus.Pending }
      }
    } ?: return false
    return ready() && reserve(text, shown, images, SendMode.Steer(run, session), keepsDraft = false) != null
  }

  private suspend fun decision(id: OperationId, intent: ThreadIntent, seen: OperationModel?): ReceiptStatus? {
    val result = try {
      lease.submit(id, intent).await()
    } catch (_: CancellationException) {
      currentCoroutineContext().ensureActive()
      return null
    } catch (_: Exception) {
      return null
    }
    val target = when (result) {
      is IntentResult.Issued -> id.takeIf { it == result.operation }
      is IntentResult.Retried -> seen?.id?.takeIf { result.reopened == Reopened.Going }
      else -> null
    } ?: return null
    return withTimeoutOrNull(60_000) {
      receipts.first { all ->
        val receipt = all[target] ?: return@first false
        (target == id || receipt.attempt > (seen?.attempt ?: 0)) && receipt.status != ReceiptStatus.Sending && receipt.status != ReceiptStatus.Saved
      }[target]?.status
    } ?: ReceiptStatus.Uncertain
  }

  override val returnedAnswers get() = slot.returnedAnswers

  override fun dismissAnswer(id: OperationId) = slot.dismissAnswer(id)

  override fun answerFromBox(action: ThreadAction.Answer, text: String): OperationId? {
    if (!engineLive || !slot.owns(bind) || text.isBlank()) return null
    val id = OperationId(newId())
    val intent = ThreadIntent.Answer(action.card.request, action.card.shown, action.answers, action.card.operation)
    val tracked = slot.trackAnswer(bind, id, text) {
      decision(id, intent, intent.seen) != ReceiptStatus.Accepted
    }
    return id.takeIf { tracked }
  }

  override fun recoverEdit(operation: OperationModel): Boolean {
    val edit = operation.decision as? DecisionSummary.EditQueued ?: return false
    if (!engineLive || !operation.canDiscard) return false
    return edits.recover(ref, QueuedEdit(edit.run, edit.text, edit.dropped)) { discard(operation) }
  }

  private fun reserve(text: String, shown: ComposerModel, images: List<LocalImage>, mode: SendMode, keepsDraft: Boolean): OperationId? {
    val now = this.images.value
    if (now.preparing > 0) return null
    val held = if (images.isEmpty()) emptySet() else now.images.mapTo(HashSet()) { it.id }
    val taken = images.filter { it.id in held }
    if ((text.isBlank() && taken.isEmpty()) || (taken.isNotEmpty() && (!takesImages() || !ImageRules.fitsOneMessage(taken)))) return null
    val operation = OperationId(newId())
    val ids = taken.map { it.id }
    val refs = taken.map { AttachmentRef(ImageRules.WIRE_TYPE, it.id, it.name, it.mimeType, it.sizeBytes) }
    pictures?.hide(composer, ids)
    val submit: (OperationId, ThreadIntent) -> Deferred<IntentResult> = { id, intent ->
      lease.submit(id, intent).also { reply ->
        reply.invokeOnCompletion { pictures?.settle(composer, ids) }
      }
    }
    val unsent: (OperationId, Refusal) -> Unit = { id, refusal ->
      pictures?.settle(composer, ids)
      lease.unsent(id, refusal)
    }
    val reserved = reserveTurn(ref) {
      slot.reserve(bind, operation, text, ParkedSubmit(newId(), mode, refs, submit, unsent, shown.paused), keepsDraft)
    }
    if (reserved) return operation
    pictures?.settle(composer, ids)
    return null
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  override fun act(action: ThreadAction) {
    if (!engineLive) return
    val operation = OperationId(newId())
    val intent =
      when (action) {
        is ThreadAction.Stop -> ThreadIntent.Stop(action.control.run, action.control.operation, action.control.leftBehind)
        is ThreadAction.Respond -> action.choice.intent(action.feedback)
        is ThreadAction.Answer -> ThreadIntent.Answer(action.card.request, action.card.shown, action.answers, action.card.operation)
        is ThreadAction.Dismiss -> ThreadIntent.Dismiss(action.card.request, action.card.shown, action.card.operation)
        is ThreadAction.ResumeQueue -> ThreadIntent.ResumeQueue(action.queue.resume)
        is ThreadAction.CancelQueued -> ThreadIntent.CancelQueued(action.message.run, action.message.operation)
        is ThreadAction.SendQueued -> ThreadIntent.SendQueued(action.message.run, action.queue.into, action.message.operation)
        is ThreadAction.MoveQueued -> ThreadIntent.MoveQueued(action.message.run, action.before?.run, action.message.operation)
        is ThreadAction.EditQueued ->
          ThreadIntent.EditQueued(
            action.message.run, action.edit.text,
            if (action.message.images.none { it.id in action.edit.dropped }) null else action.message.images.filter { it.id !in action.edit.dropped }.map(::storedRef),
            action.message.operation, action.edit.dropped, action.model,
          )
      }
    val result = lease.submit(operation, intent)
    if (action is ThreadAction.EditQueued) {
      result.invokeOnCompletion { failure ->
        if (failure == null && result.getCompleted() == IntentResult.Issued(operation)) edits.saved(ref, action.edit)
      }
    }
  }

  override fun retry(operation: OperationModel) {
    if (!engineLive || !operation.canRetry) return
    val skill = operation.skill
    if (skill != null) {
      val attempt = skill.restartForSkillAttemptId ?: return
      lease.submit(OperationId(newId()), ThreadIntent.SendQueued(skill.run, skill.into, operation, attempt))
    } else {
      lease.submit(operation.id, ThreadIntent.Retry(operation))
    }
  }

  override fun discard(operation: OperationModel) {
    if (engineLive && operation.canDiscard) lease.submit(operation.id, ThreadIntent.Discard(operation))
  }

  override fun edit(text: String) {
    if (engineLive) slot.edit(bind, text)
  }

  override val editing: StateFlow<QueuedEdit?> = edits.of(ref)

  override fun revise(edit: QueuedEdit?) {
    if (engineLive) edits.revise(ref, edit)
  }

  override fun claim(field: String): String? = if (engineLive) slot.claim(bind, field) else null

  override fun loadOlder() {
    if (open.load()) lease.loadOlder()
  }

  override fun folds(toggled: Set<String>) {
    if (open.load()) lease.folds(toggled)
  }

  override fun viewport(firstRow: String, lastRow: String) {
    if (open.load()) lease.viewport(firstRow, lastRow)
  }

  override fun presented(model: ThreadModel) {
    if (open.load()) lease.presented(model)
  }

  override fun evidence(entry: WorkEntry): EvidenceHandle? {
    val ref = entry.evidence ?: return null
    if (!engineLive) return null
    return bodies?.open(this.ref.threadId, entry.itemId, ref)
  }

  override fun close() {
    if (!open.exchange(false)) return
    lease.release()
    slot.unbind()
    held?.close()
  }
}

internal class EndedHandle(override val ref: ThreadRef, model: ThreadModel) : ThreadHandle {
  override val model: StateFlow<ThreadModel> = MutableStateFlow(model).asStateFlow()
  override val unclaimed: StateFlow<Int> = MutableStateFlow(0).asStateFlow()

  override val images: StateFlow<HeldImages> = NO_IMAGES

  override fun attach(images: List<ImageSource>): Deferred<Intake> = notTaken(images)

  override fun detach(id: String) = Unit

  override fun retryImages() = Unit

  override fun send(text: String, shown: ComposerModel, images: List<LocalImage>, offer: SendOffer, keepsDraft: Boolean): OperationId? = null

  override suspend fun redirect(text: String, shown: ComposerModel, card: ApprovalCard, images: List<LocalImage>, unchanged: () -> Boolean) = false

  override val returnedAnswers = MutableStateFlow<Map<OperationId, String>>(emptyMap()).asStateFlow()

  override fun answerFromBox(action: ThreadAction.Answer, text: String): OperationId? = null

  override fun dismissAnswer(id: OperationId) = Unit

  override fun recoverEdit(operation: OperationModel) = false

  override fun act(action: ThreadAction) = Unit

  override fun retry(operation: OperationModel) = Unit

  override fun discard(operation: OperationModel) = Unit

  override fun edit(text: String) = Unit

  override val editing: StateFlow<QueuedEdit?> = MutableStateFlow(null).asStateFlow()

  override fun revise(edit: QueuedEdit?) = Unit

  override fun claim(field: String): String? = null

  override fun loadOlder() = Unit

  override fun folds(toggled: Set<String>) = Unit

  override fun viewport(firstRow: String, lastRow: String) = Unit

  override fun presented(model: ThreadModel) = Unit

  override fun close() = Unit
}

private fun storedRef(chip: AttachmentChip) = AttachmentRef(if (chip.isImage) ImageRules.WIRE_TYPE else FILE_WIRE_TYPE, chip.id, chip.name, chip.mimeType, chip.sizeBytes)

private const val FILE_WIRE_TYPE = "file"

private val NO_IMAGES: StateFlow<HeldImages> = MutableStateFlow(HeldImages.NONE).asStateFlow()

private fun notTaken(images: List<ImageSource>): Deferred<Intake> = CompletableDeferred(Intake.nowhere(images.size))
