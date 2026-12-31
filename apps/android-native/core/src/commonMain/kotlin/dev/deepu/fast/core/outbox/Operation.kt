package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation

sealed interface OperationKind {
  /** [shown] is read from the stored payload, so the row shows what the command will send. */
  data class Message(val messageId: String, val text: String, val shown: MessageShown) : OperationKind

  /**
   * A stop or a decision made on this device. It is sent only on the session it was checked on and
   * never replayed on its own. [shown] is the request as the user saw it when deciding, which a later
   * tap is checked against; a stop names its run and has none. A decision whose stored card this version cannot read back
   * has none either: it keeps its request and what it may have done, and is never sent again.
   */
  data class Control(val command: ControlCommand, val shown: RequestShown?) : OperationKind

  /** A stored stop or decision this version cannot read back. Nothing proves what the user saw, so it is never sent and can only be discarded. */
  data object UnreadableControl : OperationKind
}

enum class HoldReason { OlderGrant, Unreadable }

/** The local outcome of one operation. Separate from what the thread shows: [Accepted] is the host's reply, [Echoed] is the thread showing the message. */
sealed interface ReceiptStatus {
  /** Every status except [Held]: how far the operation got on its way to the host. */
  sealed interface Progress : ReceiptStatus

  /** Committed on this device and never sent; waiting for an earlier message in the thread, or for what [Receipt.waitingOn] names. */
  data object Saved : Progress

  data object Sending : Progress

  /** It may have reached the host and no reply says so. A message goes again with the same id and payload; a control waits for the user. */
  data object Uncertain : Progress

  data object Accepted : Progress

  data object Echoed : Progress

  /** It may have reached the host, no reply said so, and automatic sending stopped. Retry sends the same command again. */
  data object Failed : Progress

  /** The host proved it refused the command and committed nothing, which is the only thing that lets a retry send a new command. [reason] is the host's error tag. */
  data class Rejected(val reason: String, val code: String? = null) : Progress {
    internal fun stored(): String = if (code == null) reason else "$reason\n$code"

    companion object {
      internal fun read(stored: String) = Rejected(stored.substringBefore('\n'), stored.substringAfter('\n', "").ifEmpty { null })
    }
  }

  /**
   * Nothing of it landed and nothing will send it: by the time it could go, what the user acted on
   * was proven over. A message into a run that ended, a stop of a run that is no longer executing, a
   * decision on a request that closed or changed. A message keeps this through a restart.
   */
  data class Withheld(val reason: OverReason) : Progress

  /**
   * A message into a run that may have reached the host, whose run is gone now. Whether it landed is
   * not known, so it is never sent again, under this command or another, in this process or a later
   * one. It ends when the thread shows the message, when a late reply proves the host took or
   * refused it, or when the user discards it.
   */
  data class Unconfirmed(val reason: OverReason) : Progress

  /** Nothing went out: a stop or a decision the gate kept back for what [Receipt.waitingOn] names, or a message this device could not record. Retry sends it. */
  data object NotSent : Progress

  /** Submitted under another grant, or a control this version cannot read back. A message goes only after the user confirms. [progress] is how far it got before. */
  data class Held(val reason: HoldReason, val progress: Progress) : ReceiptStatus
}

/**
 * [attempt] names the operation's latest dispatch, 0 before any. [waitingOn] is why the operation was kept on this device the last time it could have left, or null when nothing held it.
 * [armed] is a refused message the user sent again that goes on its own once the gate lets it. Its status stays [ReceiptStatus.Rejected] until it leaves.
 */
data class Receipt(val id: OperationId, val thread: ThreadId, val kind: OperationKind, val status: ReceiptStatus, val waitingOn: WaitReason? = null, val attempt: Long = 0, val armed: Boolean = false, val acceptedAt: Seq = Seq.None)

sealed interface SubmitResult {
  data class Submitted(val operation: StoredOperation) : SubmitResult

  /** A second tap on a revision already submitted. [id] is the first submission. */
  data class Duplicate(val id: OperationId) : SubmitResult

  /** A revision older than the last one sent, or images its composer no longer holds. Nothing was written. */
  data object Stale : SubmitResult

  /** The environment is not paired, or was paired again since the grant this was sent through. Nothing was written. */
  data object NotRegistered : SubmitResult
}
