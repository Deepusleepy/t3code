package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.WorkEntry
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One open thread, bound to one engine for life. Nothing throws and nothing suspends; outcomes are
 * data in [model].
 *
 * The newest handle of a thread owns its draft. Opening the thread again turns [send], [edit] and
 * [claim] on every earlier handle into no-ops for good ([send] and [claim] return null), even after
 * the newer handle closes. Earlier handles keep [model], [act], [retry] and [discard]. [send],
 * [act], [retry], [discard], [edit] and [claim] do nothing once the host is paired again or
 * forgotten.
 */
interface ThreadHandle {
  val ref: ThreadRef
  val model: StateFlow<ThreadModel>

  /** Goes up each time core holds text the field can take: the stored draft at open, a send that was not accepted, or older text a settled send no longer holds back. It never goes down. */
  val unclaimed: StateFlow<Int>

  /** The composer's images, in the order they go, and how many more are being made ready. Images a send took leave at once and come back if it was not taken. */
  val images: StateFlow<HeldImages>

  /** Makes [images] ready and takes them into the composer as one batch that outlives this handle. What does not fit, or finds the host gone, is never kept and counts as not added. */
  fun attach(images: List<ImageSource>): Deferred<Intake>

  fun detach(id: String)

  /**
   * A new operation. [text] is exactly what the field shows at the tap and [images] what the composer showed; either may be
   * empty, not both. Images go only to a host that takes uploads, never while more are being made ready, and only while they fit
   * one message together. Null: nothing was taken, keep the field.
   */
  fun send(text: String, shown: ComposerModel, images: List<LocalImage> = emptyList()): OperationId?

  /** A tap on a stop or a card. Core decides whether it is a new operation, the same one again, or nothing; the outcome shows in [model]. */
  fun act(action: ThreadAction)

  /** [operation] is the model the user acted on. Applied only while it says `canRetry`. */
  fun retry(operation: OperationModel)

  /** [operation] is the model the user acted on. Applied only while it says `canDiscard`. Nothing happens once the operation went out again since. */
  fun discard(operation: OperationModel)

  /** The field's text, saved as the draft. */
  fun edit(text: String)

  /** Puts the text core holds after the last unsettled send in front of [field] and returns the new field text. Null: there was none, keep the field. Text older than an unsettled send waits for it, so the draft stays in the order it was written. */
  fun claim(field: String): String?

  fun loadOlder()

  fun folds(toggled: Set<String>)

  /** The keys ([dev.deepu.fast.core.present.FeedRow.key]) of the first and last visible rows. A key that is not a row changes nothing. */
  fun viewport(firstRow: String, lastRow: String)

  /** A frame that shows [model] has been drawn. Once per model, and once more after each return to the front. */
  fun presented(model: ThreadModel)

  /** The body behind [entry], asked of the host only now. Null when the entry has none or the handle is closed. Close it when the entry closes. */
  fun evidence(entry: WorkEntry): EvidenceHandle? = null

  /** Where [saveFile] would write now, or why it cannot. */
  fun savePlace(): SavePlace = SavePlace.Unknown

  /**
   * Writes [contents] to [relativePath] in [folder] on the host, replacing a file already there. Writes
   * nothing when the thread's workspace is no longer [folder] by the time it can be sent.
   */
  fun saveFile(folder: SavePlace.Folder, relativePath: String, contents: String): FileWrite = FileWrite.Never

  /** Idempotent. After it every method is a no-op, and [send] and [claim] return null. */
  fun close()
}

sealed interface SavePlace {
  /** The thread's workspace on the host. */
  data class Folder(val path: String) : SavePlace

  /** The grant may not write files. Only pairing again helps. */
  data object NotPermitted : SavePlace

  /** The host has not said where this thread works. */
  data object Unknown : SavePlace
}

/** One file on its way to the host. */
interface FileWrite {
  val state: StateFlow<FileWriteState>

  /** Stops it while it is still [FileWriteState.Waiting], so nothing is written. False once it may have been sent. */
  fun cancel(): Boolean

  companion object {
    internal val Never =
      object : FileWrite {
        override val state: StateFlow<FileWriteState> = MutableStateFlow(FileWriteState.Ended(FileSave.Offline)).asStateFlow()

        override fun cancel() = false
      }
  }
}

sealed interface FileWriteState {
  /** Nothing has left this device. */
  data object Waiting : FileWriteState

  /** It may have reached the host, so it can no longer be taken back. */
  data object Sent : FileWriteState

  data class Ended(val outcome: FileSave) : FileWriteState
}

sealed interface FileSave {
  /** [relativePath] is where the host wrote it. */
  data class Saved(val relativePath: String) : FileSave

  /** The host turned it down before writing. [message] is the host's own words. */
  data class Refused(val message: String?) : FileSave

  /** The host failed once writing may have begun, so a file already there may be damaged. */
  data class Broken(val message: String?) : FileSave

  /** The thread now works in another folder, [now] when known. Nothing was sent. */
  data class Moved(val now: SavePlace) : FileSave

  data object Cancelled : FileSave

  /** No session came. Nothing was sent. */
  data object Offline : FileSave

  /** It left and no answer came. The file may have been written. */
  data object Unconfirmed : FileSave

  data object NotPermitted : FileSave
}

sealed interface ThreadAction {
  class Stop(val control: StopControl) : ThreadAction

  class Respond(val choice: ApprovalChoice, val feedback: String? = null) : ThreadAction

  class Answer(val card: QuestionCard, answers: Map<String, AnswerValue>) : ThreadAction {
    internal val answers: Map<String, AnswerValue> = answers.snapshot()
  }

  class Dismiss(val card: QuestionCard) : ThreadAction

  /** Lets the held queue start, as [queue] showed it. */
  class ResumeQueue(val queue: QueueModel) : ThreadAction

  /** Takes [message] out of the queue before it starts. */
  class CancelQueued(val message: QueuedMessage) : ThreadAction
}

private fun Map<String, AnswerValue>.snapshot(): Map<String, AnswerValue> =
  entries.associate { (key, value) -> key to if (value is AnswerValue.Multi) AnswerValue.Multi(value.values.toList()) else value }
