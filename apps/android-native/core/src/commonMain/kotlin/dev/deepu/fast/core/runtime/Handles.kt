package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.ItemBodies
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.WriteProjectFile
import dev.deepu.fast.core.lane.wire.WrittenFile
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.derive.RequestCards
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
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
  private val files: ThreadFiles? = null,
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

  override val images: StateFlow<HeldImages> = pictures?.tray(composer) ?: NO_IMAGES

  override fun attach(images: List<ImageSource>): Deferred<Intake> = pictures?.take(images) { composer.takeIf { grant.isCurrent } } ?: notTaken(images)

  override fun detach(id: String) {
    pictures?.detach(composer, id, ::engineLive)
  }

  override fun send(text: String, shown: ComposerModel, images: List<LocalImage>): OperationId? {
    if (!engineLive || (text.isBlank() && images.isEmpty()) || shown.offer == SendOffer.Unavailable) return null
    val now = this.images.value
    if (now.preparing > 0) return null
    val held = if (images.isEmpty()) emptySet() else now.images.mapTo(HashSet()) { it.id }
    val taken = images.filter { it.id in held }
    if ((text.isBlank() && taken.isEmpty()) || (taken.isNotEmpty() && (!takesImages() || !ImageRules.fitsOneMessage(taken)))) return null
    val operation = OperationId(newId())
    val mode = if (shown.offer == SendOffer.Queue) SendMode.Queue else SendMode.Auto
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
    if (slot.reserve(bind, operation, text, ParkedSubmit(newId(), mode, refs, submit, unsent, shown.paused))) return operation
    pictures?.settle(composer, ids)
    return null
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
    if (engineLive && operation.canRetry) lease.submit(operation.id, ThreadIntent.Retry(operation))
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

  override fun evidence(entry: WorkEntry): EvidenceHandle? {
    val ref = entry.evidence ?: return null
    if (!engineLive) return null
    return files?.bodies?.open(this.ref.threadId, entry.itemId, ref)
  }

  override fun savePlace(): SavePlace = files?.takeIf { engineLive }?.place(ref.threadId) ?: SavePlace.Unknown

  override fun saveFile(folder: SavePlace.Folder, relativePath: String, contents: String): FileWrite =
    files?.takeIf { engineLive }?.save(ref.threadId, folder, relativePath, contents) ?: FileWrite.Never

  override fun close() {
    if (!open.exchange(false)) return
    lease.release()
    slot.unbind()
  }
}

internal class EndedHandle(override val ref: ThreadRef, model: ThreadModel) : ThreadHandle {
  override val model: StateFlow<ThreadModel> = MutableStateFlow(model).asStateFlow()
  override val unclaimed: StateFlow<Int> = MutableStateFlow(0).asStateFlow()

  override val images: StateFlow<HeldImages> = NO_IMAGES

  override fun attach(images: List<ImageSource>): Deferred<Intake> = notTaken(images)

  override fun detach(id: String) = Unit

  override fun send(text: String, shown: ComposerModel, images: List<LocalImage>): OperationId? = null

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

/** What a live thread reaches on its host beyond its stream: item bodies on demand, and files in its workspace. */
internal class ThreadFiles(
  val bodies: ItemBodies,
  private val port: HostPort,
  private val scope: CoroutineScope,
  private val workspace: (ThreadId) -> String?,
  private val writes: () -> Boolean,
) {
  fun place(thread: ThreadId): SavePlace = if (!writes()) SavePlace.NotPermitted else workspace(thread)?.let(SavePlace::Folder) ?: SavePlace.Unknown

  fun save(thread: ThreadId, folder: SavePlace.Folder, relativePath: String, contents: String): FileWrite {
    val state = MutableStateFlow<FileWriteState>(FileWriteState.Waiting)
    scope.launch {
      val session = port.session()
      val now = place(thread)
      when {
        session == null -> state.compareAndSet(FileWriteState.Waiting, FileWriteState.Ended(if (port.refused) FileSave.NotPermitted else FileSave.Offline))
        now != folder -> state.compareAndSet(FileWriteState.Waiting, FileWriteState.Ended(if (now == SavePlace.NotPermitted) FileSave.NotPermitted else FileSave.Moved(now)))
        state.compareAndSet(FileWriteState.Waiting, FileWriteState.Sent) ->
          state.value = FileWriteState.Ended(saved(port.callOn(session, PlainRpcs.writeProjectFile, WriteProjectFile(folder.path, relativePath.trim(), contents))))
      }
    }
    return object : FileWrite {
      override val state: StateFlow<FileWriteState> = state.asStateFlow()

      override fun cancel() = state.compareAndSet(FileWriteState.Waiting, FileWriteState.Ended(FileSave.Cancelled))
    }
  }

  private fun saved(outcome: Outcome<WrittenFile>): FileSave =
    when (outcome) {
      is Outcome.Ok -> FileSave.Saved(outcome.value.relativePath)
      is Outcome.Refused -> if (outcome.step in BEFORE_WRITING) FileSave.Refused(outcome.message) else FileSave.Broken(outcome.message)
      Outcome.Offline -> FileSave.Offline
      Outcome.NotPermitted -> FileSave.NotPermitted
      Outcome.Unconfirmed, is Outcome.Unreadable -> FileSave.Unconfirmed
    }

  private companion object {
    val BEFORE_WRITING =
      setOf("workspace_path_outside_root", "resolved_path_outside_root", "path_not_file", "binary_file", "realpath-workspace-root", "realpath-target", "stat", "make-directory")
  }
}

private val NO_IMAGES: StateFlow<HeldImages> = MutableStateFlow(HeldImages.NONE).asStateFlow()

private fun notTaken(images: List<ImageSource>): Deferred<Intake> = CompletableDeferred(Intake.nowhere(images.size))
