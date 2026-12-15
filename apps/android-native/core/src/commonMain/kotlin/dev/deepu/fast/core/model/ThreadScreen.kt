package dev.deepu.fast.core.model

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import kotlinx.serialization.Serializable

@Serializable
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

@Serializable
data class ThreadHeader(val title: String, val subtitle: String?, val status: RowStatus)

@Serializable
enum class HistoryState { Complete, HasOlder, LoadingOlder, OlderFailed }

@Serializable
data class ComposerState(
  val run: RunControl,
  val modelLabel: String?,
  val canSend: Boolean,
  /** The last stop for the shown run did not reach the server; the run is still going. */
  val stopFailed: Boolean = false,
)

@Serializable
sealed interface RunControl {
  @Serializable data object Idle : RunControl

  @Serializable data class Running(val runId: RunId, val sinceEpochMs: Long?) : RunControl

  @Serializable data class Stopping(val runId: RunId) : RunControl
}

@Serializable
sealed interface PendingCard {
  val requestId: RuntimeRequestId
}

@Serializable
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

@Serializable
data class ApprovalOption(val decision: ApprovalDecision, val label: String, val warning: String? = null)

@Serializable
enum class ApprovalDecision(val wire: String) {
  Accept("accept"),
  AcceptForSession("acceptForSession"),
  AcceptAlways("acceptAlways"),
  Decline("decline"),
  Cancel("cancel"),
}

@Serializable
data class QuestionCard(
  override val requestId: RuntimeRequestId,
  val questions: List<Question>,
  val dismissible: Boolean,
  val inFlight: Boolean,
  val answerable: Boolean = true,
) : PendingCard

@Serializable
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

@Serializable
data class QuestionOption(val label: String, val description: String?, val value: String?)

@Serializable
sealed interface Answer {
  @Serializable data class Single(val value: String) : Answer

  @Serializable data class Multi(val values: List<String>) : Answer
}
