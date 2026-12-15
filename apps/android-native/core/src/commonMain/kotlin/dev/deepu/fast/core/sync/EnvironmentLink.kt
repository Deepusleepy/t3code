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
import kotlinx.coroutines.withTimeoutOrNull

data class Backoff(val initialMs: Long = 500, val maxMs: Long = 15_000) {
  fun delayFor(attempt: Int, random: Random = Random.Default): Long {
    val base = (initialMs shl attempt.coerceAtMost(10)).coerceAtMost(maxMs)
    return base / 2 + random.nextLong(base / 2 + 1)
  }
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
) {
  private val _session = MutableStateFlow<RpcSession?>(null)
  val session: StateFlow<RpcSession?> = _session.asStateFlow()
  private val _status = MutableStateFlow(ConnectionStatus.Connecting)
  val status: StateFlow<ConnectionStatus> = _status.asStateFlow()
  private val wakeups = Channel<Unit>(Channel.CONFLATED)
  private val active = MutableStateFlow(true)
  @Volatile private var job: Job? = null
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
    val oldSession = _session.value
    _status.value = ConnectionStatus.Connecting
    launchOwner { owner ->
      retire(old, oldSession)
      run(owner)
    }
  }

  private fun launchOwner(body: suspend (Job) -> Unit) {
    val owner = scope.launch(start = CoroutineStart.LAZY) { body(coroutineContext.job) }
    job = owner
    owner.start()
  }

  private suspend fun retire(old: Job?, session: RpcSession?) {
    if (session != null) {
      session.cancel()
      withTimeoutOrNull(RETIRE_TIMEOUT_MS) { session.ended.await() }
    }
    old?.cancelAndJoin()
    _session.value = null
  }

  /** Skips the current backoff, for app foreground or network change. */
  fun wake() {
    wakeups.trySend(Unit)
  }

  /** Stops reconnecting and drops the socket until [resume]; subscriptions resume from their cursors. */
  fun pause() {
    active.value = false
    _session.value?.close()
  }

  /** Reconnects now; a live socket quiet for longer than [maxQuietMs] is replaced, since it may be dead. */
  fun resume(maxQuietMs: Long) {
    active.value = true
    val current = _session.value
    if (current != null && current.quietForMs() > maxQuietMs) current.cancel()
    wakeups.trySend(Unit)
  }

  /** Drops the current socket so every subscription goes through its resume path. */
  fun dropConnection() {
    _session.value?.cancel()
  }

  suspend fun awaitSession(): RpcSession = session.filterNotNull().first { it.isOpen }

  fun stop() {
    val old = job
    val session = _session.value
    job = null
    _status.value = ConnectionStatus.Offline
    scope.launch { retire(old, session) }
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
      val url = webSocketUrl(origin)
      val session =
        try {
          RpcSession.open(sockets, url, authorizer.headers(current, "GET", url), this, nowMs, liveness)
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
      if (session != null && job !== owner) {
        session.close()
        return@coroutineScope
      }
      if (session != null && !active.value) {
        session.close()
        attempt = 0
        continue
      }
      if (session != null) {
        attempt = 0
        _session.value = session
        _status.value = ConnectionStatus.Connected
        lastEnd = session.ended.await()
        _session.value = null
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
