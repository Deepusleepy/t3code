package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredOperation

sealed interface OperationKind {
  /** [draftRevision] is null for a message imported from the old app, which kept no draft revisions. */
  data class Message(val messageId: String, val text: String, val draftRevision: Long?) : OperationKind

  /** A stop or a decision. Sent only on a live session, never replayed on its own. */
  data object Control : OperationKind
}

enum class HoldReason { OlderGrant, Imported }

/** The local outcome of one operation. Separate from what the thread shows: [Accepted] is the host's reply, [Echoed] is the thread showing the message. */
sealed interface ReceiptStatus {
  /** Every status except [Held]: how far the operation got on its way to the host. */
  sealed interface Progress : ReceiptStatus

  /** Committed on this device; waiting for a session or for an earlier message in the thread. */
  data object Saved : Progress

  data object Sending : Progress

  /** The reply was lost. A message goes again with the same id and payload; a control waits for the user. */
  data object Uncertain : Progress

  data object Accepted : Progress

  data object Echoed : Progress

  /** The outcome stayed unknown and automatic sending stopped. Retry sends the same command again. */
  data object Failed : Progress

  /** The host proved it refused the command. Retry sends a new one. [reason] is the host's error tag, or null for a rejection the old app recorded without one. */
  data class Rejected(val reason: String?) : Progress

  /** Nothing went out: a control issued with no live session, or a message this device could not record. Retry sends it. */
  data object NotSent : Progress

  /** Submitted under another grant or imported from the old app. It goes only after the user confirms. */
  data class Held(val reason: HoldReason) : ReceiptStatus
}

data class Receipt(val id: OperationId, val thread: ThreadId, val kind: OperationKind, val status: ReceiptStatus)

sealed interface SubmitResult {
  data class Submitted(val operation: StoredOperation) : SubmitResult

  /** A second tap on a revision already submitted. [id] is the first submission. */
  data class Duplicate(val id: OperationId) : SubmitResult

  /** A revision older than the last one sent. Nothing was written. */
  data object Stale : SubmitResult

  data object NotRegistered : SubmitResult
}
