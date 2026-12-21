package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.derive.RequestCards
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@OptIn(ExperimentalAtomicApi::class)
internal class LiveHandle(override val ref: ThreadRef, private val lease: ThreadLease, bind: DraftSlot.Bind, private val grant: GrantLease, private val newId: () -> String) : ThreadHandle {
  private val open = AtomicBoolean(true)
  private val slot = bind.slot
  private val bind = bind.id

  private val engineLive: Boolean
    get() = open.load() && grant.isCurrent

  override val model: StateFlow<ThreadModel>
    get() = lease.model

  override val unclaimed: StateFlow<Int>
    get() = slot.unclaimed

  override fun send(text: String, shown: ComposerModel, attachments: List<AttachmentRef>): OperationId? {
    if (!engineLive || text.isBlank() || shown.offer == SendOffer.Unavailable) return null
    val operation = OperationId(newId())
    val mode = if (shown.offer == SendOffer.Queue) SendMode.Queue else SendMode.Auto
    return if (slot.reserve(bind, operation, text, ParkedSubmit(newId(), mode, attachments.toList(), lease::submit, lease::unsent, shown.paused))) operation else null
  }

  override fun act(action: ThreadAction) {
    if (!engineLive) return
    val operation = OperationId(newId())
    val intent =
      when (action) {
        is ThreadAction.Stop -> ThreadIntent.Stop(action.control.run, action.control.operation)
        is ThreadAction.Respond -> ThreadIntent.Respond(action.choice.request, action.choice.shown, RequestCards.decisionOf(action.choice.kind), action.feedback, action.choice.holder)
        is ThreadAction.Answer -> ThreadIntent.Answer(action.card.request, action.card.shown, action.answers, action.card.operation)
        is ThreadAction.Dismiss -> ThreadIntent.Dismiss(action.card.request, action.card.shown, action.card.operation)
        is ThreadAction.ResumeQueue -> ThreadIntent.ResumeQueue(action.queue.resume)
        is ThreadAction.CancelQueued -> ThreadIntent.CancelQueued(action.message.run, action.message.cancel)
      }
    lease.submit(operation, intent)
  }

  override fun retry(operation: OperationModel) {
    if (engineLive && operation.canRetry) lease.submit(operation.id, ThreadIntent.Retry(operation.id))
  }

  override fun discard(operation: OperationModel) {
    if (engineLive && operation.canDiscard) lease.submit(operation.id, ThreadIntent.Discard(operation))
  }

  override fun edit(text: String) {
    if (engineLive) slot.edit(bind, text)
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

  override fun close() {
    if (!open.exchange(false)) return
    lease.release()
    slot.unbind()
  }
}

internal class EndedHandle(override val ref: ThreadRef, model: ThreadModel) : ThreadHandle {
  override val model: StateFlow<ThreadModel> = MutableStateFlow(model).asStateFlow()
  override val unclaimed: StateFlow<Int> = MutableStateFlow(0).asStateFlow()

  override fun send(text: String, shown: ComposerModel, attachments: List<AttachmentRef>): OperationId? = null

  override fun act(action: ThreadAction) = Unit

  override fun retry(operation: OperationModel) = Unit

  override fun discard(operation: OperationModel) = Unit

  override fun edit(text: String) = Unit

  override fun claim(field: String): String? = null

  override fun loadOlder() = Unit

  override fun folds(toggled: Set<String>) = Unit

  override fun viewport(firstRow: String, lastRow: String) = Unit

  override fun presented(model: ThreadModel) = Unit

  override fun close() = Unit
}
