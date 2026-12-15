package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation

sealed interface OperationKind {
  /** [draftRevision] is null for a message imported from the old app, which kept no draft revisions. */
  data class Message(val messageId: String, val text: String, val draftRevision: Long?) : OperationKind

  /**
   * A stop or a decision made on this device. It is sent only on the session it was checked on and
   * never replayed on its own. [shown] is the request as the user saw it when deciding, which a later
   * tap is checked against; a stop names its run and has none.
   */
  data class Control(val command: ControlCommand, val shown: RequestShown?) : OperationKind

  /** A decision the old app queued. Nothing records what the user saw, so it is never sent and can only be discarded. */
  data object ImportedControl : OperationKind
}

enum class HoldReason { OlderGrant, Imported }

/** The local outcome of one operation. Separate from what the thread shows: [Accepted] is the host's reply, [Echoed] is the thread showing the message. */
sealed interface ReceiptStatus {
  /** Every status except [Held]: how far the operation got on its way to the host. */
  sealed interface Progress : ReceiptStatus

  /** Committed on this device and never sent; waiting for a session, for an earlier message in the thread, or for its thread to catch up. */
  data object Saved : Progress

  data object Sending : Progress

  /** It may have reached the host and no reply says so. A message goes again with the same id and payload; a control waits for the user. */
  data object Uncertain : Progress

  data object Accepted : Progress

  data object Echoed : Progress

  /** The outcome stayed unknown and automatic sending stopped. Retry sends the same command again. */
  data object Failed : Progress

  /** The host proved it refused the command and committed nothing, which is the only thing that lets a retry send a new command. [reason] is the host's error tag. */
  data class Rejected(val reason: String) : Progress

  /** A message into a run that never left this device, because by the time it could go this device knew the run was gone. Nothing will send it. */
  data class Withheld(val reason: String) : Progress

  /**
   * A message into a run that may have reached the host, whose run is gone now. Whether it landed is
   * not known, so it is never sent again, under this command or another. It ends when the thread
   * shows the message or the user discards it.
   */
  data class Unconfirmed(val reason: String) : Progress

  /** Nothing went out: a control issued with no live session, or a message this device could not record. Retry sends it. */
  data object NotSent : Progress

  /** Submitted under another grant or imported from the old app. A message goes only after the user confirms. */
  data class Held(val reason: HoldReason) : ReceiptStatus
}

data class Receipt(val id: OperationId, val thread: ThreadId, val kind: OperationKind, val status: ReceiptStatus)

sealed interface SubmitResult {
  data class Submitted(val operation: StoredOperation) : SubmitResult

  /** A second tap on a revision already submitted. [id] is the first submission. */
  data class Duplicate(val id: OperationId) : SubmitResult

  /** A revision older than the last one sent. Nothing was written. */
  data object Stale : SubmitResult

  /** The environment is not paired, or was paired again since the grant this was sent through. Nothing was written. */
  data object NotRegistered : SubmitResult
}
