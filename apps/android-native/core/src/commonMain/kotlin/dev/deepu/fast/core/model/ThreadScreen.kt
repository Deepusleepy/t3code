package dev.deepu.fast.core.model

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef

data class ThreadScreenState(
  val ref: ThreadRef,
  val header: ThreadHeader,
  val rows: List<FeedRow>,
  val history: HistoryState,
  val sync: SyncState,
  val composer: ComposerState,
  val pending: List<PendingCard>,
) {
  companion object {
    fun empty(ref: ThreadRef) =
      ThreadScreenState(
        ref = ref,
        header = ThreadHeader(title = "", subtitle = null, status = RowStatus.Idle),
        rows = emptyList(),
        history = HistoryState.Complete,
        sync = SyncState.Cached,
        composer = ComposerState(run = RunControl.Idle, modelLabel = null, canSend = false),
        pending = emptyList(),
      )
  }
}

data class ThreadHeader(val title: String, val subtitle: String?, val status: RowStatus)

enum class HistoryState { Complete, HasOlder, LoadingOlder, OlderFailed }

data class ComposerState(
  val run: RunControl,
  val modelLabel: String?,
  val canSend: Boolean,
  /** The last stop for the shown run did not reach the server; the run is still going. */
  val stopFailed: Boolean = false,
)

sealed interface RunControl {
  data object Idle : RunControl

  data class Running(val runId: RunId, val sinceEpochMs: Long?) : RunControl

  data class Stopping(val runId: RunId) : RunControl
}

sealed interface PendingCard {
  val requestId: RuntimeRequestId
}

data class ApprovalCard(
  override val requestId: RuntimeRequestId,
  val kind: String,
  val title: String,
  val detail: String,
  val reason: String?,
  val options: List<ApprovalOption>,
  val supportsFeedback: Boolean,
  val inFlight: Boolean,
  val answerable: Boolean = true,
) : PendingCard

data class ApprovalOption(val decision: ApprovalDecision, val label: String, val warning: String? = null)

enum class ApprovalDecision(val wire: String) {
  Accept("accept"),
  AcceptForSession("acceptForSession"),
  AcceptAlways("acceptAlways"),
  Decline("decline"),
  Cancel("cancel"),
}

data class QuestionCard(
  override val requestId: RuntimeRequestId,
  val questions: List<Question>,
  val dismissible: Boolean,
  val inFlight: Boolean,
  val answerable: Boolean = true,
) : PendingCard

data class Question(
  val id: String,
  val header: String?,
  val prompt: String,
  val options: List<QuestionOption>,
  val multiSelect: Boolean,
  val minSelections: Int,
  val required: Boolean,
  val allowCustomAnswer: Boolean,
  val initialAnswer: String? = null,
  val optional: Boolean = false,
)

data class QuestionOption(val label: String, val description: String?, val value: String?)

sealed interface Answer {
  data class Single(val value: String) : Answer

  data class Multi(val values: List<String>) : Answer
}
