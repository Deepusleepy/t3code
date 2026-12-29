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
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.ItemBodies
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
) : ThreadHandle {
  private val open = AtomicBoolean(true)
  private val slot = bind.slot
  private val bind = bind.id

  private val engineLive: Boolean
    get() = open.load() && grant.isCurrent

  override val model: StateFlow<ThreadModel>
    get() = lease.model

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
        SendOffer.Steer, SendOffer.Redirect -> SendMode.SteerNow
        SendOffer.Queue -> SendMode.Queue
        SendOffer.Answer, SendOffer.Unavailable -> return null
      }
    val now = this.images.value
    if (now.preparing > 0) return null
    val held = if (images.isEmpty()) emptySet() else now.images.mapTo(HashSet()) { it.id }
    val taken = images.filter { it.id in held }
    if ((text.isBlank() && taken.isEmpty()) || (taken.isNotEmpty() && (!takesImages() || !ImageRules.fitsOneMessage(taken)))) return null
    val operation = OperationId(newId())
    if (offer == SendOffer.Redirect) for (card in shown.redirects) card.choices.firstOrNull { it.kind == ChoiceKind.Decline }?.let { act(ThreadAction.Respond(it)) }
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
    if (slot.reserve(bind, operation, text, ParkedSubmit(newId(), mode, refs, submit, unsent, shown.paused), keepsDraft)) return operation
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
            action.message.operation,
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
    if (engineLive && operation.canRetry) lease.submit(operation.id, ThreadIntent.Retry(operation))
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
