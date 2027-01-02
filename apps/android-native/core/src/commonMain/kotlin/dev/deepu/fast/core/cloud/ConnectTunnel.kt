package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SessionAuthority
import dev.deepu.fast.core.auth.ticketUrl
import dev.deepu.fast.core.engine.ConnectFailure
import dev.deepu.fast.core.engine.ConnectFailureKind
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.runtime.SessionModel
import kotlinx.coroutines.CompletableDeferred

internal class ConnectTunnel(
  val route: ConnectRoute,
  private val account: CloudAccountEngine,
  private val transport: HttpTransport,
) {
  fun moved(next: ConnectRoute) = ConnectTunnel(next, account, transport)
  val marker get() = account.marker(route.id, checkNotNull(route.membership).accountId)
  val resumeOnly = account.resuming(route.id)
  val first get() = account.tunnelFirst(route.id)
  fun networkChanged() = account.networkChanged(route.id)

  private suspend fun approved(current: () -> Boolean): CloudDial.Connected {
    check(current())
    val access = account.connect(route.id) as? CloudDial.Connected ?: error("Connect approval required")
    val targetOrigin = Origin.parse(access.credential.origin)
    check(current() && account.isCurrent(access) && targetOrigin != null && targetOrigin.scheme == "https" && targetOrigin.reachableFromDevice())
    return access
  }

  suspend fun authority(current: () -> Boolean) = Authority(approved(current), current)

  inner class Authority(private val access: CloudDial.Connected, private val current: () -> Boolean) : SessionAuthority.Verified {
    override val unauthorized = CompletableDeferred<SessionModel.SignedOut>()
    val origin: Origin = Origin.parse(access.credential.origin) ?: route.origin
    val scopes get() = access.credential.scopes

    private suspend fun headers(method: String, url: String): List<Pair<String, String>> {
      check(current())
      return account.headers(access, method, url).also { check(current()) }
    }

    fun preload(): ConnectShell? {
      if (account.slowLink()) return null
      val http = account.shellHttp ?: return null
      val highRtt = account.cellular()
      val headerGrace = if (highRtt) ConnectShell.HIGH_RTT_HEADER_GRACE_MS else ConnectShell.HEADER_GRACE_MS
      val bodyGrace = if (highRtt) ConnectShell.HIGH_RTT_BODY_GRACE_MS else ConnectShell.BODY_GRACE_MS
      return ConnectShell(headerGrace, bodyGrace) { started ->
        val url = origin.value + "/api/orchestration/shell?omitIdleSubagents=1&omitOlderSettled=1&omitOlderDelegatedTasks=1&compactShell=1&compactIds=1"
        val signed = headers("GET", url) + (SubscribeWire.PROTOCOL_HEADER to ORCHESTRATION_PROTOCOL.toString())
        http.load(HttpRequest("GET", url, signed), started)?.takeIf { current() && account.isCurrent(access) }
      }
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
      val active = approved(current)
      check(active.credential.scopes == scopes)
      val signed = account.headers(active, request.method, request.url)
      check(current())
      return transport.execute(request.copy(headers = request.headers + signed)).also {
        check(current() && account.isCurrent(active))
        if (it.code == 401) account.revoke(active)
      }
    }

    override suspend fun upgrade(url: String, open: suspend (String, List<Pair<String, String>>) -> SessionPort): SessionPort {
      val generation = checkNotNull(account.networkGeneration(route.id))
      return try {
        try {
          open(url, headers("GET", url))
        } catch (failure: ConnectFailure) {
          if (failure.kind != ConnectFailureKind.Unauthorized) throw failure
          val target = ticketUrl(origin, url, { throw failure }) { ticket ->
            account.proof(access, "GET", url, ticket)
          }
          check(current() && account.isCurrent(access))
          open(target, emptyList())
        }
      } catch (failure: ConnectFailure) {
        if (failure.kind == ConnectFailureKind.Unauthorized) account.revoke(access)
        else if (current()) account.tunnelFailed(access, generation)
        throw failure
      }
    }
  }
}
