package dev.deepu.fast.core

import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ThreadListState
import dev.deepu.fast.core.model.ThreadScreenState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Everything the UI may ask of the client. All state is render-ready and all work runs off the
 * calling thread. Every method is safe to call from the main thread and never blocks it.
 */
interface FastClient {
  /** Loading until cached environments and list rows are published, so the first screen never guesses. */
  val startup: StateFlow<Startup>
  val environments: StateFlow<List<EnvironmentSummary>>
  val threadList: StateFlow<ThreadListState>

  suspend fun pair(input: String): PairResult

  /** Starts reading cached rows for a thread the user is about to open (touch-down, list visibility). */
  fun prefetch(ref: ThreadRef)

  /** The returned session's state already holds cached rows when they were prefetched. */
  fun openThread(ref: ThreadRef): ThreadSession

  /** A signed-in URL for the host's own web UI at `path`, for screens the native app does not draw. */
  suspend fun webUrl(environmentId: EnvironmentId, path: String): String?

  /** Loads the next page of server-omitted older settled threads into [threadList]. */
  fun loadOlderSettled() {}

  /** The app came to the foreground: reconnect now and probe any quiet socket before replacing it. */
  fun onForeground() {}

  /** The app left the foreground: persist everything open, then drop sockets after a short grace. */
  fun onBackground() {}
}

sealed interface Startup {
  data object Loading : Startup

  data object Ready : Startup

  data class Failed(val reason: String) : Startup
}

interface ThreadSession : AutoCloseable {
  val ref: ThreadRef
  val state: StateFlow<ThreadScreenState>

  fun loadOlder()

  /** Expands a deferred-work fold in place from the server. */
  fun expandDeferredWork(anchorItemId: String, cursor: String) {}

  /** Fetches the full body of a preview-compacted turn item on demand. */
  fun hydrateItem(itemId: String) {}

  fun send(text: String)

  /** Stops [runId], the run the composer showed when the user tapped Stop; does nothing once that run has ended. */
  fun stop(runId: RunId)

  fun respond(requestId: RuntimeRequestId, decision: ApprovalDecision, feedback: String? = null)

  fun answer(requestId: RuntimeRequestId, answers: Map<String, Answer>)

  fun dismissQuestion(requestId: RuntimeRequestId)

  /** Sends a user message whose delivery failed again, with the same message id. */
  fun retry(messageId: MessageId) {}

  /** Drops a user message whose delivery failed. */
  fun discard(messageId: MessageId) {}
}

@Serializable
data class EnvironmentSummary(
  val id: EnvironmentId,
  val label: String,
  val origin: String,
  val connection: ConnectionStatus,
)

@Serializable
enum class ConnectionStatus { Connecting, Connected, Reconnecting, Offline, AuthExpired }

@Serializable
sealed interface PairResult {
  @Serializable data class Paired(val environment: EnvironmentSummary) : PairResult

  @Serializable data class Failed(val reason: PairFailure, val message: String) : PairResult
}

@Serializable
enum class PairFailure { InvalidLink, Unreachable, ProtocolMismatch, CodeRejected, Unknown }
