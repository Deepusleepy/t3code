package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Why a host ended a stream with a failure. */
enum class RefusalKind {
  /** The grant may not read this resource. Asking again on the same grant cannot help. */
  Forbidden,

  /** The host could not build the projection. Worth a bounded number of retries. */
  Projection,
  Other,
}

sealed interface StreamEnd {
  /** The host closed a stream that should stay open. */
  data object Completed : StreamEnd

  data class Refused(val kind: RefusalKind, val detail: String, val failure: ExitResult.Failure) : StreamEnd

  /** The session went away under the stream. */
  data object Lost : StreamEnd
}

/**
 * Receives one stream. Calls arrive in wire order on the session's router, so an implementation
 * hands the work elsewhere and returns at once.
 */
interface StreamSink {
  /** `text[start, end)` is one chunk's `values` array, unparsed. */
  fun chunk(text: String, start: Int, end: Int)

  /** Called once, after the last chunk. */
  fun ended(end: StreamEnd)
}

interface StreamHandle {
  /** When a part of this stream's answer last arrived, on the engine's monotonic clock. A large one comes in many parts and is handed on whole. */
  val heardAtMs: Long

  /** Grants the host credit for one more chunk. The engine withholds it while decoded work is waiting. */
  fun ack()

  /** The stream holds everything the host had when it was asked. From here on it only trickles. */
  fun caughtUp()

  fun cancel()
}

class SessionLoss(val reason: String)

internal class DispatchDenied : Exception()

/** A stream the engine will want from the host, asked for before the host is known so its first answer costs no round trip of its own. */
class StreamAsk(val tag: String, val payload: String)

/**
 * One winning socket, as much of it as the engine needs. The session behind it owns framing,
 * request ids, acknowledgement windows and pings.
 */
interface SessionPort {
  /**
   * What the host is, asked once per socket. Until it completes nothing proves which host this is. It fails for a host that is
   * not the paired environment.
   */
  val info: Deferred<ServerInfo>

  /** Full configs the host sends after [info] while its late discovery settles. Ends within seconds. */
  val laterConfigs: Flow<ServerInfo>
    get() = emptyFlow()

  val ended: Deferred<SessionLoss>

  /** When the host was last heard, on the engine's monotonic clock. */
  val heardAtMs: Long

  /** How long the host took to say what it is, the first measure of how fast this network answers. */
  val firstAnswerMs: Long
    get() = 0

  val pingRttMs: Long
    get() = 0

  /** Whether a stream still waits for what the host had when it was asked. */
  val isLoading: Boolean
    get() = false

  /** How much longer than usual an answer may take, for what this session is still carrying. */
  val extraPatienceMs: Long
    get() = 0

  val commands: CommandPort

  /** Puts [ask] on the wire before the host is known. What it brings waits for a [subscribe] with the same tag and payload, or is thrown away. */
  fun askAhead(ask: StreamAsk) = Unit

  /** Puts the subscribe on the wire before it returns, or takes over the same one asked for ahead. [payload] is the request's JSON object as text. */
  fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle

  /**
   * One request and its one reply. [payload] is the request's JSON object as text; [read] reads the
   * success value on the socket's reader. Throws what the session throws: [dev.deepu.fast.core.net.RequestNotSent]
   * when nothing left, [dev.deepu.fast.core.net.ConnectionLost] or [dev.deepu.fast.core.net.ReplyTimeout] when no
   * answer came, [dev.deepu.fast.core.net.RpcFailed] when the host answered with a failure.
   */
  suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T

  suspend fun <T> guardedCall(tag: String, payload: String, read: (JsonReader) -> T, allowed: () -> Boolean): T {
    if (!allowed()) throw DispatchDenied()
    return call(tag, payload, read)
  }

  /** Asks for a sign of life, which leaves before this returns and so ahead of anything sent after it. True once the host is heard, false once the session ended. */
  fun probe(): Deferred<Boolean>

  fun close()

  /** Ends a session whose host may be gone, without waiting for it to say goodbye. */
  fun abandon() = close()
}

enum class ConnectFailureKind {
  Unreachable,
  RouteRefused,

  /** The host answered, and not with a session. Asking again soon gets the same answer. */
  Declined,

  /** The host refused the grant. Only pairing again can help. */
  Unauthorized;

  companion object {
    /**
     * A tunnel without its host answers with any error, even a 404, and may have it back within a second. A protocol mismatch, a
     * rate limit, and a page or a redirect where a socket belongs, as from a hotel's Wi-Fi or a tunnel's sign-in, stay a while.
     */
    internal fun of(httpCode: Int?): ConnectFailureKind =
      when (httpCode) {
        401, 403 -> Unauthorized
        426, 429, in 200..399 -> Declined
        else -> Unreachable
      }
  }
}

class ConnectFailure(val kind: ConnectFailureKind, cause: Throwable? = null) : Exception("connect failed: $kind", cause)

fun interface SessionConnector {
  val unauthorized: Deferred<*>? get() = null

  fun networkChanged() = Unit

  /** The user acts and wants the host now, so an address that refused is asked again too. */
  fun insisted() = Unit

  /**
   * A session for the engine's grant, once its host proved to be the paired one. [ackWindow] is how many chunks per
   * acknowledgement the host last said it supports, or 1 when it never said. [opened] is told of every socket that opens on the
   * way and may ask through it ahead. [claim] is asked once, after the proof and before anything depends on the session; when it
   * answers no, another session was kept and this one is closed. Throws [ConnectFailure].
   */
  suspend fun connect(ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit, claim: () -> Boolean): SessionPort
}

/** One HTTP reply the engine cannot use. */
class FillFailed(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

fun interface FillPort {
  /** The body of the history page before [cursor], asked for in the forms of [optIns], over a pooled connection. Throws [FillFailed]. */
  suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String
}
