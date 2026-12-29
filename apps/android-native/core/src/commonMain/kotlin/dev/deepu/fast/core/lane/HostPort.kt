package dev.deepu.fast.core.lane

import dev.deepu.fast.core.engine.DispatchDenied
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** How one plain request ended. Nothing about it throws. */
internal sealed interface Outcome<out R> {
  data class Ok<R>(val value: R) : Outcome<R>

  /** The host answered no. For a command it proved it committed nothing. [message] is the host's own words. */
  data class Refused(val tag: String, val message: String?) : Outcome<Nothing> {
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
 * the host deduplicates by command id, so it sends the same text once more when the socket is lost,
 * the reply never comes, or the host fails without saying whether it acted: the second answer is the
 * one on its receipt. A request that never left is tried once more on the next session either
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

  suspend fun <P, R> callOn(session: SessionPort, rpc: Rpc<P, R>, payload: P, allowed: (() -> Boolean)? = null): Outcome<R> =
    send(rpc, rpc.encode(payload), resends = 0, sentBefore = false, bound = session, allowed = allowed)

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

  /** [command] over [session] alone, for a caller that decided to send it from what that session said. */
  suspend fun <P, R> commandOn(session: SessionPort, rpc: CommandRpc<P, R>, payload: P, sentBefore: Boolean, allowed: (() -> Boolean)? = null): Outcome<R> =
    send(rpc, rpc.encode(payload), resends = 1, sentBefore, bound = session, allowed = allowed)

  private suspend fun <R> send(rpc: Rpc<*, R>, text: String, resends: Int, sentBefore: Boolean, bound: SessionPort? = null, allowed: (() -> Boolean)? = null): Outcome<R> {
    var left = resends
    var unsent = 1
    var mayHaveLeft = sentBefore
    while (true) {
      if (bound != null && (sessions.value !== bound || bound.ended.isCompleted)) return if (mayHaveLeft) Outcome.Unconfirmed else Outcome.Offline
      val session =
        bound ?: session()
          ?: return when {
            mayHaveLeft -> Outcome.Unconfirmed
            refused -> Outcome.NotPermitted
            else -> Outcome.Offline
          }
      try {
        if (allowed == null) return Outcome.Ok(session.call(rpc.tag, text, rpc.read))
        val context = currentCoroutineContext()
        return Outcome.Ok(session.guardedCall(rpc.tag, text, rpc.read) {
          context.isActive && sessions.value === session && !session.ended.isCompleted && allowed()
        })
      } catch (_: DispatchDenied) {
        return if (mayHaveLeft) Outcome.Unconfirmed else Outcome.NotPermitted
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
        if (bound != null && failed.failure.causes.any { it is FailureCause.Die && "Unknown request tag" in it.defect }) return Outcome.Refused("Unsupported", null)
        val answer = refused(failed, command = resends > 0)
        if (answer != Outcome.Unconfirmed || left-- == 0) return answer
        mayHaveLeft = true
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
    return Outcome.Refused(refusalTag(failed), raw?.let(::messageOf)).saying(raw)
  }

  private fun messageOf(raw: String): String? {
    var message: String? = null
    try {
      val r = JsonReader(raw)
      if (r.isObject()) r.readMembers(ErrorKeys) { if (r.isString()) message = r.readString() else r.skipValue() }
    } catch (fault: WireFault) {
      return null
    }
    return message
  }

  private object ErrorKeys : KeyTable("error") {
    init {
      key("message")
    }
  }

  private companion object {
    const val AUTHORIZATION = "EnvironmentAuthorizationError"
  }
}
