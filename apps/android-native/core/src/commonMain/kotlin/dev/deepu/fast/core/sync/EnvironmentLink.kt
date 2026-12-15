package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.RequestAuthorizer
import dev.deepu.fast.core.auth.webSocketUrl
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.SessionEnd
import dev.deepu.fast.core.net.WireSocketFactory
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class Backoff(val initialMs: Long = 500, val maxMs: Long = 15_000, val healthyMs: Long = 60_000) {
  fun delayFor(attempt: Int, random: Random = Random.Default): Long {
    val base = (initialMs shl attempt.coerceAtMost(10)).coerceAtMost(maxMs)
    return base / 2 + random.nextLong(base / 2 + 1)
  }

  /**
   * Whether a stream that synchronized at [syncedAtMs] earned a fresh backoff. One that ended in a
   * resync earns it only after staying live for [healthyMs], so a resync loop still slows down.
   */
  fun isHealthy(syncedAtMs: Long?, nowMs: Long, resynced: Boolean): Boolean =
    syncedAtMs != null && (!resynced || nowMs - syncedAtMs >= healthyMs)
}

/**
 * Keeps one authorized socket open for an environment: connects, waits out backoff after a loss,
 * and publishes each new session. Subscriptions watch [session] and reissue themselves from their
 * own committed cursors whenever a new session appears.
 */
class EnvironmentLink(
  private val scope: CoroutineScope,
  private val sockets: WireSocketFactory,
  private val credential: suspend () -> Credential?,
  private val authorizer: RequestAuthorizer,
  private val nowMs: () -> Long,
  private val liveness: Liveness = Liveness(),
  private val backoff: Backoff = Backoff(),
  private val ackWindow: () -> Int = { 1 },
) {
  private val _session = MutableStateFlow<RpcSession?>(null)
  val session: StateFlow<RpcSession?> = _session.asStateFlow()
  private val _status = MutableStateFlow(ConnectionStatus.Connecting)
  val status: StateFlow<ConnectionStatus> = _status.asStateFlow()
  private val wakeups = Channel<Unit>(Channel.CONFLATED)
  private val active = MutableStateFlow(true)
  @Volatile private var job: Job? = null
  private val publication = Mutex()
  var lastEnd: SessionEnd? = null
    private set

  fun start() {
    if (job?.isActive == true) return
    launchOwner { owner -> run(owner) }
  }

  /**
   * Ends the current connection so every subscription sees it lost, then connects again with the
   * stored credential.
   */
  fun restart() {
    val old = job
    _status.value = ConnectionStatus.Connecting
    launchOwner { owner ->
      retire(old)
      run(owner)
    }
  }

  private fun launchOwner(body: suspend (Job) -> Unit) {
    val owner = scope.launch(start = CoroutineStart.LAZY) { body(coroutineContext.job) }
    job = owner
    owner.start()
  }

  private suspend fun retire(old: Job?) {
    val session = publication.withLock { _session.value }
    if (session != null) {
      session.cancel()
      withTimeoutOrNull(RETIRE_TIMEOUT_MS) { session.ended.await() }
    }
    old?.cancelAndJoin()
  }

  /** Skips the current backoff, for app foreground or network change. */
  fun wake() {
    wakeups.trySend(Unit)
  }

  /** Stops reconnecting and drops the socket until [resume]; subscriptions resume from their cursors. */
  fun pause() {
    active.value = false
    _session.value?.close()
    wakeups.trySend(Unit)
  }

  private var probeJob: Job? = null

  /**
   * Reconnects if paused/offline; if a live socket has been quiet longer than [maxQuietMs], probes
   * it with a Ping first and replaces it only if the probe fails, keeping active subscriptions warm.
   */
  fun resume(maxQuietMs: Long) {
    active.value = true
    val current = _session.value
    if (current != null && current.isOpen && current.quietForMs() > maxQuietMs) {
      if (probeJob?.isActive != true) {
        probeJob =
          scope.launch {
            val alive = current.probe(FOREGROUND_PROBE_TIMEOUT_MS)
            if (!alive && _session.value === current) {
              current.cancel()
              wakeups.trySend(Unit)
            }
          }
      }
      return
    }
    wakeups.trySend(Unit)
  }

  /** Drops the current socket so every subscription goes through its resume path. */
  fun dropConnection() {
    _session.value?.cancel()
  }

  suspend fun awaitSession(): RpcSession = session.filterNotNull().first { it.isOpen }

  private suspend fun publish(owner: Job, session: RpcSession): Boolean =
    publication.withLock {
      if (job !== owner || !active.value) return@withLock false
      _session.value = session
      true
    }

  private suspend fun loadCredential(): Credential? =
    try {
      credential()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (unreadable: Exception) {
      null
    }

  private suspend fun run(owner: Job) = coroutineScope {
    var attempt = 0
    while (true) {
      if (job !== owner) return@coroutineScope
      if (!active.value) {
        _status.value = ConnectionStatus.Offline
        active.first { it }
      }
      val current = loadCredential()
      val origin = current?.let { Origin.parse(it.origin) }
      if (current == null || origin == null) {
        _status.value = ConnectionStatus.AuthExpired
        return@coroutineScope
      }
      _status.value = if (attempt == 0) ConnectionStatus.Connecting else ConnectionStatus.Reconnecting
      val window = ackWindow().coerceIn(1, 4)
      val url = webSocketUrl(origin, ackWindow = window)
      val session =
        try {
          RpcSession.open(sockets, url, authorizer.headers(current, "GET", url), this, nowMs, liveness, ackWindow = window)
        } catch (lost: ConnectionLost) {
          lastEnd = lost.end
          val code = (lost.end as? SessionEnd.Closed)?.httpCode
          if (code == 401 || code == 403) {
            _status.value = ConnectionStatus.AuthExpired
            return@coroutineScope
          }
          if (code == 426) {
            _status.value = ConnectionStatus.Offline
            return@coroutineScope
          }
          null
        }
      if (session != null && !publish(owner, session)) {
        session.close()
        if (job !== owner) return@coroutineScope
        attempt = 0
        continue
      }
      if (session != null) {
        attempt = 0
        _status.value = ConnectionStatus.Connected
        try {
          lastEnd = session.ended.await()
        } finally {
          _session.compareAndSet(session, null)
          session.cancel()
        }
        if (job !== owner) return@coroutineScope
        if (!active.value) {
          attempt = 0
          continue
        }
        _status.value = ConnectionStatus.Reconnecting
      }
      val wait = backoff.delayFor(attempt++)
      withTimeoutOrNull(wait) { wakeups.receive() }
    }
  }
}

private const val RETIRE_TIMEOUT_MS = 2_000L
private const val FOREGROUND_PROBE_TIMEOUT_MS = 1_500L
