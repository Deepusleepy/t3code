package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.runtime.Front
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

class EngineDispatchers(
  val engine: CoroutineDispatcher,
  val owners: CoroutineDispatcher,
  val decode: CoroutineDispatcher,
  val background: CoroutineDispatcher = decode,
) {
  internal var encode: CoroutineDispatcher = decode
}

data class EngineBounds(
  /** Threads kept in memory. Threads on screen are admitted past it; recently viewed ones leave first. */
  val maxResident: Int = 6,
  val maxModelBytes: Long = 16L * 1024 * 1024,
  /** A thread on screen is never asked to shrink below this. */
  val minThreadBytes: Long = 1L * 1024 * 1024,
  /** How long a thread stays resident and subscribed after its last lease ended. */
  val retainedMs: Long = 180_000,
  /** How long the socket outlives the app going to the background. */
  val backgroundGraceMs: Long = 20_000,
  val activeBackgroundGraceMs: Long = backgroundGraceMs * 3,
  val lockedRunningGraceMs: Long = (backgroundGraceMs * 3) / 2,
  /** How long after that an idle socket stays when keeping it is cheap: on an unmetered network, with the screen on. */
  val idleSocketMs: Long = 80_000,
  val resumeSpareAfterMs: Long = 200,
  val heartbeatDeadMs: Long = 25_000,
  /** An unanswered check takes back the word "current" after three times the time the host usually takes, within these two. */
  val probeMs: Long = 1_500,
  val probeMostMs: Long = 8_000,
  /** An unanswered check dials a spare session after twice that time, within these two. The least is about what a phone's radio takes to wake. */
  val spareAfterMs: Long = 150,
  val spareAfterMostMs: Long = 5_000,
  /** A session not heard for this long after a check is given up even when no spare could be reached. */
  val giveUpMs: Long = 15_000,
  /** A touch checks a session the host was not heard on for this long. */
  val touchQuietMs: Long = 1_000,
  val touchQuietSlowMs: Long = 3_000,
  val highRttMs: Long = 300,
  /** A session in front is checked after this silence. A live host says something every 20 s, so a healthy session costs no ping. */
  val silentMs: Long = 25_000,
  /** The quiet stretch after which an idle thread is written to the cache. */
  val settleMs: Long = 500,
  val connectBaseMs: Long = 500,
  /** The longest wait between tries behind the front, and in front between tries a host keeps answering with a no or a drop. */
  val connectMaxMs: Long = 15_000,
  /** How far apart tries start in front at first. [RetryPace] says how they slow down. */
  val retryMs: Long = 1_000,
  /** A session that lasted this long did not fail for being connected. */
  val healthyMs: Long = 10_000,
  /** Decoded work one stream may have waiting for its owner before the host stops getting credit. */
  val softPendingChars: Long = 2L * 1024 * 1024,
  /** Past this the stream is recovered instead of buffered. */
  val hardPendingChars: Long = 32L * 1024 * 1024,
  /** Token patches published and not yet reported drawn. At this many the owner stops patching until a frame is drawn. */
  val unpresentedPatches: Int = 2,
  /** Fail-safe refill interval when streaming credit is exhausted and no draw report arrives. */
  val creditRefillMs: Long = 250,
  /** An open markdown block longer than this is patched on the owner's pool, not the socket reader. */
  val inlineOpenBlockChars: Int = 4_096,
  /** The quiet stretch after the last keystroke before a draft is written. */
  val draftSaveMs: Long = 1_500,
  val draftMaxWaitMs: Long = 10_000,
) {
  internal var jitter: (Long) -> Long = { interval ->
    val spread = interval / 5
    interval + Random.nextLong(-spread, spread + 1)
  }

  internal fun backoffMs(times: Int): Long = jitter(minOf(connectBaseMs shl minOf(times - 1, 16), connectMaxMs)).coerceAtMost(connectMaxMs)
}

enum class ViewSource {
  /** The whole resident state: what the host sent, or the stored base it is being resumed from. Its freshness says which. */
  Live,

  /** The stored tail of an earlier visit. For display only: it never backs an action. */
  Paint,
}

/** What became of a stop or a decision whose reply never arrived, once the thread caught up again. */
enum class ControlOutcome {
  /** The thread is catching up to find out. */
  Checking,

  /** The state the user acted on still stands, so the same tap may go again. Nothing is resent without it. */
  RetryOffered,

  /** The thread moved on: the decision landed or no longer applies. */
  Superseded,

  /** The request is still open, but no longer as the user saw it. The decision may have landed, so it holds the request until the host settles it. */
  AwaitingHost,
}

/**
 * One published version of a thread. [revision] only grows; the same [state] instance means nothing
 * in it changed. [currentOn] is the session [state] is current on, published with it in one value
 * so nothing can pair a state with a session it was not current on.
 */
class ThreadView internal constructor(
  val revision: Long,
  val state: ThreadState?,
  val source: ViewSource,
  val freshness: Freshness,
  val controls: Map<OperationId, ControlOutcome>,
  internal val currentOn: Long,
  val confirmedSession: SessionIdentity? = null,
)

class SessionIdentity internal constructor()

class ShellView(val revision: Long, val state: ShellState?, val source: ViewSource, val freshness: Freshness, val confirmedSession: SessionIdentity? = null)

sealed interface LinkState {
  data object Connecting : LinkState

  data object Online : LinkState

  /** [retryInMs] is null while nothing is scheduled, as in the background. */
  data class Offline(val reason: String, val retryInMs: Long?) : LinkState

  /** The host refused the grant. Only pairing again helps. */
  data object Unauthorized : LinkState
}

internal sealed interface EngineMessage {
  class Write(val change: CacheChange, val seq: Seq) : EngineMessage

  class ModelBytes(val owner: ThreadOwner, val bytes: Long) : EngineMessage

  class BaseUnusable(val thread: ThreadId) : EngineMessage

  class Deleted(val thread: ThreadId) : EngineMessage

  class Forbidden(val thread: ThreadId) : EngineMessage

  class Hurry(val owner: ThreadOwner) : EngineMessage

  class Visit(val owner: ThreadOwner, val request: VisitRequest) : EngineMessage

  data object ShellPublished : EngineMessage

  class Listed(val moves: ListMoves) : EngineMessage

  /** The host answered a stream on this session, or the stream asks no more. */
  data object Served : EngineMessage

  /** The thread's stream caught up, or stopped trying to. */
  class Answered(val owner: ThreadOwner) : EngineMessage
}

internal class EngineParts(
  val owner: Owner,
  val forms: FormLedger,
  val ids: AttemptIds,
  val limits: StreamLimits,
  val bounds: EngineBounds,
  val nowMs: () -> Long,
  val faults: FaultSink,
  val onError: (Throwable) -> Unit,
  val elapsedMs: () -> Long,
  val front: () -> Front,
  val scope: CoroutineScope,
  val dispatchers: EngineDispatchers,
  val storage: Storage,
  val fills: FillPort,
  val grant: Grant,
  val threadsChanged: () -> Unit,
  val scrollActive: () -> Boolean = { false },
  val toEngine: (EngineMessage) -> Unit,
) {
  val encodeScope = CoroutineScope(scope.coroutineContext + dispatchers.encode)
  val decodeScope = CoroutineScope(scope.coroutineContext + dispatchers.decode)
  val backgroundDecodeScope = CoroutineScope(scope.coroutineContext + dispatchers.background)
  val visitMarks = VisitMarks()
}
