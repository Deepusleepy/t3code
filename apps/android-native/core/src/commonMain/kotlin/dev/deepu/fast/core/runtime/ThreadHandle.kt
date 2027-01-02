package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.WorkEntry
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

/**
 * One open thread, bound to one engine for life. Outcomes are data in [model].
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

  val hasOutgoingTurn: Boolean get() = false

  val editing: StateFlow<QueuedEdit?>

  /** Goes up each time core holds text the field can take: the stored draft at open, a send that was not accepted, or older text a settled send no longer holds back. It never goes down. */
  val unclaimed: StateFlow<Int>

  /** The composer's images, in the order they go, and how many more are being made ready. Images a send took leave at once and come back if it was not taken. */
  val images: StateFlow<HeldImages>

  /** Makes [images] ready and takes them into the composer as one batch that outlives this handle. What does not fit, or finds the host gone, is never kept and counts as not added. */
  fun attach(images: List<ImageSource>): Deferred<Intake>

  fun detach(id: String)

  /** Tries again to read the composer's stored images after [images] said that failed. */
  fun retryImages()

  /**
   * A new operation. [text] is exactly what the field shows at the tap and [images] what the composer showed; either may be
   * empty, not both. Images go only to a host that takes uploads, never while more are being made ready, and only while they fit
   * one message together. Null: nothing was taken, keep the field. [offer] is one of [shown]'s, never [SendOffer.Answer], which
   * is a [ThreadAction.Answer]. Use [redirect] for [SendOffer.Redirect]. With
   * [keepsDraft] the text did not come from the field, so the stored draft stays as it is.
   */
  fun send(text: String, shown: ComposerModel, images: List<LocalImage> = emptyList(), offer: SendOffer = shown.offer, keepsDraft: Boolean = false): OperationId?

  suspend fun redirect(text: String, shown: ComposerModel, card: ApprovalCard, images: List<LocalImage>, unchanged: () -> Boolean): Boolean

  fun answerFromBox(action: ThreadAction.Answer, text: String): OperationId?

  val returnedAnswers: StateFlow<Map<OperationId, String>>

  fun dismissAnswer(id: OperationId)

  fun recoverEdit(operation: OperationModel): Boolean

  /** A tap on a stop or a card. Core decides whether it is a new operation, the same one again, or nothing; the outcome shows in [model]. */
  fun act(action: ThreadAction)

  /** [operation] is the model the user acted on. Applied only while it says `canRetry`. */
  fun retry(operation: OperationModel)

  /** [operation] is the model the user acted on. Applied only while it says `canDiscard`. Nothing happens once the operation went out again since. */
  fun discard(operation: OperationModel)

  /** The field's text, saved as the draft. */
  fun edit(text: String)

  fun revise(edit: QueuedEdit?)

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

  /** Idempotent. After it every method is a no-op, and [send] and [claim] return null. */
  fun close()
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

  class SendQueued(val queue: QueueModel, val message: QueuedMessage) : ThreadAction

  class MoveQueued(val message: QueuedMessage, val before: QueuedMessage?) : ThreadAction

  class EditQueued(val message: QueuedMessage, val edit: QueuedEdit, val model: ModelPick? = null) : ThreadAction
}

private fun Map<String, AnswerValue>.snapshot(): Map<String, AnswerValue> =
  entries.associate { (key, value) -> key to if (value is AnswerValue.Multi) AnswerValue.Multi(value.values.toList()) else value }
