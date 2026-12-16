package dev.deepu.fast.core.net

import kotlinx.serialization.json.JsonObject

data class Liveness(
  val idleBeforePingMs: Long = 5_000,
  val pingEveryMs: Long = 5_000,
  val inboundTimeoutMs: Long = 15_000,
  val pongGraceMs: Long = 5_000,
  val openTimeoutMs: Long = 15_000,
  val replyTimeoutMs: Long = 30_000,
)

sealed interface SessionEnd {
  data class Closed(val failure: Throwable?, val httpCode: Int?) : SessionEnd
}

open class ConnectionLost(val end: SessionEnd) : RuntimeException("connection lost: $end")

/** The session had already ended, so the request never left this device. */
class RequestNotSent(end: SessionEnd) : ConnectionLost(end)

/** The socket stayed up but no reply came; the server may or may not have acted. */
class ReplyTimeout(val tag: String) : RuntimeException("$tag got no reply")

class RpcFailed(val tag: String, val failure: ExitResult.Failure) : RuntimeException("$tag failed: ${failure.describe()}") {
  val typedError: JsonObject? = failure.causes.firstNotNullOfOrNull { (it as? FailureCause.Fail)?.error as? JsonObject }
}
