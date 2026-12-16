package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.present.ThreadModel
import kotlinx.coroutines.flow.StateFlow

/** One open thread, bound to one engine for life. Nothing throws and nothing suspends; outcomes are data in [model]. */
interface ThreadHandle {
  val ref: ThreadRef
  val model: StateFlow<ThreadModel>

  /** Goes up each time core holds text the field can take: the stored draft at open, a send that was not accepted, or older text a settled send no longer holds back. It never goes down. */
  val unclaimed: StateFlow<Int>

  /** A new operation. [text] is exactly what the field shows at the tap. Null: nothing was taken, keep the field. */
  fun send(text: String, shown: ComposerModel, attachments: List<AttachmentRef> = emptyList()): OperationId?

  /** A tap on a stop or a card. Core decides whether it is a new operation, the same one again, or nothing; the outcome shows in [model]. */
  fun act(action: ThreadAction)

  /** [operation] is the model the user acted on. Applied only while it says `canRetry`. */
  fun retry(operation: OperationModel)

  /** [operation] is the model the user acted on. Applied only while it says `canDiscard`. Nothing happens once the operation went out again since. */
  fun discard(operation: OperationModel)

  /** View state. None of these is an operation, so none returns an id. */
  fun edit(text: String)

  /** Puts the text core holds after the last unsettled send in front of [field] and returns the new field text. Null: there was none, keep the field. Text older than an unsettled send waits for it, so the draft stays in the order it was written. */
  fun claim(field: String): String?

  fun loadOlder()

  fun folds(toggled: Set<String>)

  /** The keys ([dev.deepu.fast.core.present.FeedRow.key]) of the first and last visible rows. A key that is not a row changes nothing. */
  fun viewport(firstRow: String, lastRow: String)

  /** A frame that shows [model] has been drawn. Once per model, and once more after each return to the front. */
  fun presented(model: ThreadModel)

  /** Idempotent. After it every method is a no-op; send and act return null. */
  fun close()
}

sealed interface ThreadAction {
  class Stop(val control: StopControl) : ThreadAction

  class Respond(val choice: ApprovalChoice, val feedback: String? = null) : ThreadAction

  class Answer(val card: QuestionCard, answers: Map<String, AnswerValue>) : ThreadAction {
    internal val answers: Map<String, AnswerValue> = answers.snapshot()
  }

  class Dismiss(val card: QuestionCard) : ThreadAction
}

private fun Map<String, AnswerValue>.snapshot(): Map<String, AnswerValue> =
  entries.associate { (key, value) -> key to if (value is AnswerValue.Multi) AnswerValue.Multi(value.values.toList()) else value }
