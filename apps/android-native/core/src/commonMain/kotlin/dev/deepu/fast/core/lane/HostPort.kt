package dev.deepu.fast.core.lane

import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RequestNotSent
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.outbox.isProvenRefusal
import dev.deepu.fast.core.outbox.refusalTag
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** How one plain request ended. Nothing about it throws. */
internal sealed interface Outcome<out R> {
  data class Ok<R>(val value: R) : Outcome<R>

  /**
   * The host answered no. For a command it proved it committed nothing. [message] is the host's own words. [threadIdTaken]
   * says a launch asked for a thread the host already has.
   */
  data class Refused(val tag: String, val message: String?, val threadIdTaken: Boolean = false) : Outcome<Nothing> {
    /** The whole error as the host sent it, for a caller that tells its fields apart. */
    var error: String? = null
      private set

    fun saying(error: String?): Refused = apply { this.error = error }
  }

  /** No session came within the wait and nothing left this device. */
  data object Offline : Outcome<Nothing>

  /** It left and no answer came, even if no session came back to send it again. The host may have acted. */
  data object Unconfirmed : Outcome<Nothing>

  /** The grant may not do this. Only pairing again helps. */
  data object NotPermitted : Outcome<Nothing>

  /** The host answered with something this build cannot read. */
  data class Unreadable(val detail: String) : Outcome<Nothing>
}

/**
 * One host's plain lane on the engine's live socket. [call] sends once. [command] sends a payload
 * the host deduplicates by command id, so it sends the same text once more when the socket is lost
 * or the reply never comes. A request that never left is tried once more on the next session either
 * way. Replies are read on the socket's reader. Nothing is queued, cached or kept past the call.
 *
 * `sentBefore` is true when an earlier try of the same request may have reached the host. Then a
 * try that cannot leave is [Outcome.Unconfirmed], never [Outcome.Offline], since the host may have acted.
 */
internal class HostPort(
  val sessions: StateFlow<SessionPort?>,
  private val link: StateFlow<LinkState>,
  private val hurry: () -> Unit,
  private val waitMs: Long = 10_000,
) {
  suspend fun <P, R> call(rpc: Rpc<P, R>, payload: P, sentBefore: Boolean = false): Outcome<R> = send(rpc, rpc.encode(payload), resends = 0, sentBefore)

  suspend fun <P, R> callOn(session: SessionPort, rpc: Rpc<P, R>, payload: P): Outcome<R> =
    send(rpc, rpc.encode(payload), resends = 0, sentBefore = false, bound = session)

  /**
   * The next live session that is not [after], however long it takes. [delayed] is told once when it
   * takes longer than a request would wait; `true` means the host turned this grant away.
   */
  suspend fun nextSession(after: SessionPort?, delayed: (refused: Boolean) -> Unit): SessionPort {
    session(after)?.let { return it }
    delayed(refused)
    return sessions.first { it != null && it !== after && !it.ended.isCompleted }!!
  }

  private suspend fun session(after: SessionPort? = null): SessionPort? {
    fun usable(session: SessionPort?) = session?.takeUnless { it === after || it.ended.isCompleted }
    usable(sessions.value)?.let { return it }
    hurry()
    return withTimeoutOrNull(waitMs) {
      sessions.combine(link) { session, state -> usable(session) to state }.first { (session, state) -> session != null || state.givesUp() }.first
    }
  }

  private val refused: Boolean
    get() = link.value == LinkState.Unauthorized

  suspend fun <P, R> command(rpc: CommandRpc<P, R>, payload: P, sentBefore: Boolean = false): Outcome<R> = send(rpc, rpc.encode(payload), resends = 1, sentBefore)

  private suspend fun <R> send(rpc: Rpc<*, R>, text: String, resends: Int, sentBefore: Boolean, bound: SessionPort? = null): Outcome<R> {
    var left = resends
    var unsent = 1
    var mayHaveLeft = sentBefore
    while (true) {
      if (bound != null && (sessions.value !== bound || bound.ended.isCompleted)) return Outcome.Offline
      val session =
        bound ?: session()
          ?: return when {
            mayHaveLeft -> Outcome.Unconfirmed
            refused -> Outcome.NotPermitted
            else -> Outcome.Offline
          }
      try {
        return Outcome.Ok(session.call(rpc.tag, text, rpc.read))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (notSent: RequestNotSent) {
        if (bound != null || unsent-- == 0) return if (mayHaveLeft) Outcome.Unconfirmed else Outcome.Offline
      } catch (lost: ConnectionLost) {
        mayHaveLeft = true
        if (left-- == 0) return Outcome.Unconfirmed
      } catch (timeout: ReplyTimeout) {
        mayHaveLeft = true
        if (left-- == 0) return Outcome.Unconfirmed
      } catch (failed: RpcFailed) {
        return refused(failed, command = resends > 0)
      } catch (fault: WireFault) {
        return Outcome.Unreadable(fault.message.orEmpty())
      }
    }
  }

  private fun LinkState.givesUp(): Boolean = this == LinkState.Unauthorized || (this is LinkState.Offline && retryInMs == null)

  private fun refused(failed: RpcFailed, command: Boolean): Outcome<Nothing> {
    if (failed.errorTag == AUTHORIZATION) return Outcome.NotPermitted
    val proven = if (command) isProvenRefusal(failed) else failed.failure.causes.any { it is FailureCause.Fail }
    if (!proven) return Outcome.Unconfirmed
    val raw = failed.failure.causes.firstNotNullOfOrNull { (it as? FailureCause.Fail)?.raw }
    val tag = refusalTag(failed)
    return (raw?.let { refusalOf(tag, it) } ?: Outcome.Refused(tag, null)).saying(raw)
  }

  private fun refusalOf(tag: String, raw: String): Outcome.Refused {
    var message: String? = null
    var taken = false
    try {
      val r = JsonReader(raw)
      if (r.isObject()) r.readMembers(ErrorKeys) { key ->
        when {
          key == ErrorKeys.message && r.isString() -> message = r.readString()
          key == ErrorKeys.threadIdTaken && r.isBoolean() -> taken = r.readBoolean()
          else -> r.skipValue()
        }
      }
    } catch (fault: WireFault) {
      return Outcome.Refused(tag, null)
    }
    return Outcome.Refused(tag, message, taken)
  }

  private object ErrorKeys : KeyTable("error") {
    val message = key("message")
    val threadIdTaken = key("threadIdTaken")
  }

  private companion object {
    const val AUTHORIZATION = "EnvironmentAuthorizationError"
  }
}
