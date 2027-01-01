package dev.deepu.fast.core.auth

import dev.deepu.fast.core.engine.ConnectFailure
import dev.deepu.fast.core.engine.ConnectFailureKind
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.persist.Registration
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.SessionModel
import dev.deepu.fast.core.runtime.SignOutReason
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SessionAuthority(
  private val platform: CorePlatform,
  registration: Registration,
  private val origin: Origin,
  private val grant: Grant,
  private val warmed: suspend () -> Unit,
) {
  private class Access(val credential: Credential, val proofs: Proofs, val hash: String) {
    suspend fun headers(method: String, url: String) =
      listOf("Authorization" to "DPoP ${credential.accessToken}", "DPoP" to proofs.sign(method, url, hash))
  }

  private val refusal = CompletableDeferred<SessionModel.SignedOut>()
  val unauthorized: Deferred<SessionModel.SignedOut> get() = refusal

  @OptIn(ExperimentalCoroutinesApi::class)
  val session: SessionModel get() = if (refusal.isCompleted) refusal.getCompleted() else SessionModel.Renewing

  private val lock = Mutex()
  private var current: Access? = null
  private val ticketRoutes = MutableStateFlow(emptySet<Origin>())
  /** Where the last exchange got no answer from a host, so the next one goes alone until it does. */
  private val unansweredAt = MutableStateFlow(emptySet<Origin>())
  private val dialing = HttpTransport { platform.http.execute(it.copy(opensSession = true)) }
  private val pairedOrigin = registration.origin
  private val ref = registration.credential
  private val env = registration.owner.env

  private fun signedOut(reason: SignOutReason): Nothing {
    refusal.complete(SessionModel.SignedOut(reason))
    throw ConnectFailure(ConnectFailureKind.Unauthorized)
  }

  private fun hash(token: String) = unpadded.encode(platform.proofKeys.sha256(token.encodeToByteArray()))

  private fun remember(credential: Credential, proofs: Proofs): Access {
    grant.learn(credential.scopes)
    return Access(credential, proofs, hash(credential.accessToken)).also { current = it }
  }

  private suspend fun load(): Access {
    warmed()
    val secret = platform.vault.read(ref) ?: signedOut(SignOutReason.KeyLost)
    val credential = try {
      Credential.decodeJson(secret)
    } catch (_: WireFault) {
      signedOut(SignOutReason.KeyLost)
    }
    if (credential.binding == TokenBinding.Bearer) signedOut(SignOutReason.LegacyBearer)
    val sameOrigin = credential.origin == pairedOrigin || credential.origin == origin.value
    if (!sameOrigin || credential.environmentId != env || credential.binding != TokenBinding.Dpop(ref.key)) signedOut(SignOutReason.Refused)
    val key = platform.proofKeys.load(ref.key) ?: signedOut(SignOutReason.KeyLost)
    return remember(credential, Proofs(key, platform.nowMs, platform.newId))
  }

  interface Verified : HttpTransport {
    val unauthorized: Deferred<SessionModel.SignedOut>
    suspend fun upgrade(url: String, open: suspend (String, List<Pair<String, String>>) -> SessionPort): SessionPort
  }

  fun useTunnel(scopes: List<String>?) {
    grant.learn(scopes ?: current?.credential?.scopes.orEmpty())
  }

  fun grantRefused(): Nothing = signedOut(SignOutReason.Refused)

  suspend fun verify(target: Origin): Verified = signedRoute(target, false, { false }) { true }.also { it.confirmIdentity() }

  fun route(target: Origin, alternatives: Boolean = false, hasTunnel: () -> Boolean = { false }, valid: () -> Boolean = { true }): Verified =
    signedRoute(target, alternatives, hasTunnel, valid)

  private fun signedRoute(target: Origin, alternatives: Boolean, hasTunnel: () -> Boolean, valid: () -> Boolean): SignedRoute {
    if (!origin.allows(target)) throw Downgrade()
    return SignedRoute(target, alternatives, hasTunnel, valid)
  }

  private enum class Identity { Unknown, Descriptor, Session }

  private inner class SignedRoute(
    private val target: Origin,
    private val alternatives: Boolean,
    private val hasTunnel: () -> Boolean,
    private val valid: () -> Boolean,
  ) : Verified {
    override val unauthorized get() = this@SessionAuthority.unauthorized
    private val renewal = Mutex()
    @Volatile private var identity = Identity.Unknown

    private fun proving(session: SessionPort): SessionPort {
      session.info.invokeOnCompletion { failure -> if (failure == null) identity = Identity.Session }
      return session
    }

    suspend fun confirmIdentity() {
      if (identity != Identity.Unknown) return
      checkRoute()
      var code: Int? = null
      val descriptor =
        try {
          EnvironmentHttp { request -> dialing.execute(request).also { code = it.code } }.discover(target)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          val kind = ConnectFailureKind.of(code)
          throw ConnectFailure(if (kind == ConnectFailureKind.Unauthorized) ConnectFailureKind.Declined else kind)
        }
      checkRoute()
      if (descriptor.environmentId != env.value) throw WrongHost()
      identity = Identity.Descriptor
    }

    private suspend fun refused(reason: SignOutReason, renewalDenied: Boolean = false): Nothing {
      confirmIdentity()
      checkRoute()
      if (identity != Identity.Session && (reason == SignOutReason.Revoked || reason == SignOutReason.Expired) && hasTunnel()) {
        throw ConnectFailure(ConnectFailureKind.RouteRefused)
      }
      if (alternatives && identity != Identity.Session && reason == SignOutReason.Refused) {
        throw ConnectFailure(if (renewalDenied) ConnectFailureKind.RouteRefused else ConnectFailureKind.Unreachable)
      }
      signedOut(reason)
    }

    private suspend fun checkRoute() {
      currentCoroutineContext().ensureActive()
      if (!valid()) throw ConnectFailure(ConnectFailureKind.Unreachable)
    }

    private suspend fun send(request: HttpRequest): HttpResponse {
      checkRoute()
      require(request.url.startsWith(target.value + "/"))
      return platform.http.execute(request)
    }

    private suspend fun renewed(active: Access): HttpResponse =
      try {
        exchanged(active).also { unansweredAt.update { if (target in it) it - target else it } }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        unansweredAt.update { it + target }
        throw failure
      }

    /** The exchange and the question which host answers it leave together, and nothing of the answer is used before the host is known. */
    private suspend fun exchanged(active: Access): HttpResponse = coroutineScope {
      val exchange = exchangeRequest(target, active.credential.accessToken, active.proofs, pairing = false).copy(opensSession = true)
      val answered = async(start = CoroutineStart.UNDISPATCHED) { send(exchange) }
      val identified = async(start = if (target in unansweredAt.value) CoroutineStart.LAZY else CoroutineStart.UNDISPATCHED) { runCatching { confirmIdentity() } }
      val response = answered.await()
      if (response.code !in setOf(200, 401, 403)) {
        identified.cancel()
        throw ConnectFailure(ConnectFailureKind.of(response.code))
      }
      identified.await().getOrThrow()
      response
    }

    private suspend fun access(rejected: Access? = null): Access = renewal.withLock {
      val active = lock.withLock {
        if (refusal.isCompleted) throw ConnectFailure(ConnectFailureKind.Unauthorized)
        current ?: load()
      }
      if (active !== rejected && active.credential.expiresAtEpochMs - 60_000 > platform.nowMs()) return active
      val response = renewed(active)
      if (response.code != 200) refused(response.refusal(), renewalDenied = response.code == 401)
      val next = try {
        response.credential(env, origin, ref.key, platform.nowMs())
      } catch (_: IllegalArgumentException) {
        refused(SignOutReason.Refused)
      } catch (_: WireFault) {
        refused(SignOutReason.Refused)
      }
      lock.withLock {
        checkRoute()
        if (refusal.isCompleted) throw ConnectFailure(ConnectFailureKind.Unauthorized)
        if (current !== active) return checkNotNull(current)
        platform.vault.write(ref, Credential.encodeJson(next))
        remember(next, active.proofs)
      }
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
      require(request.url.startsWith(target.value + "/"))
      suspend fun send(active: Access) = send(request.copy(headers = request.headers + active.headers(request.method, request.url)))
      return try {
        val active = access()
        val first = send(active)
        if (first.code != 401) return first
        val reason = first.refusal()
        if (reason == SignOutReason.Revoked || reason == SignOutReason.ClockSkew) refused(reason)
        val second = send(access(active))
        if (second.code == 401) refused(second.refusal())
        second
      } catch (_: ProofKeyLost) {
        signedOut(SignOutReason.KeyLost)
      }
    }

    override suspend fun upgrade(url: String, open: suspend (String, List<Pair<String, String>>) -> SessionPort): SessionPort {
      require(url.startsWith(target.webSocketBase + "/"))
      try {
        if (target !in ticketRoutes.value) {
          val active = access()
          try {
            val headers = active.headers("GET", url)
            checkRoute()
            return proving(open(url, headers))
          } catch (failure: ConnectFailure) {
            if (failure.kind != ConnectFailureKind.Unauthorized) throw failure
            confirmIdentity()
          }
        }
        val ticketUrl = ticketUrl(target, url, { refused(it.refusal()) }) { ticket ->
          access().proofs.sign("GET", url, hash(ticket))
        }
        checkRoute()
        return proving(open(ticketUrl, emptyList())).also {
          ticketRoutes.update { if (target in it) it else it + target }
        }
      } catch (_: ProofKeyLost) {
        signedOut(SignOutReason.KeyLost)
      } catch (failure: ConnectFailure) {
        if (failure.kind == ConnectFailureKind.Unauthorized && !refusal.isCompleted) refused(SignOutReason.Refused)
        throw failure
      }
    }
  }
}

internal suspend fun HttpTransport.ticketUrl(
  target: Origin,
  url: String,
  denied: suspend (HttpResponse) -> Nothing,
  sign: suspend (String) -> String,
): String {
  val endpoint = target.value + "/api/auth/websocket-ticket"
  val rpc = execute(HttpRequest("POST", "$endpoint/rpc"))
  val response = if (rpc.code == 404) execute(HttpRequest("POST", endpoint)) else rpc
  if (response.code == 403) denied(response)
  if (response.code != 200) throw ConnectFailure(ConnectFailureKind.Unreachable)
  val ticket = response.field("ticket")?.takeIf { it.isNotBlank() } ?: throw ConnectFailure(ConnectFailureKind.Unreachable)
  return url + "&wsTicket=" + PairingLinks.formEncode(ticket) + "&dpop=" + sign(ticket)
}

private fun HttpResponse.refusal() = when (field("credentialFailureReason")) {
  "session_expired" -> SignOutReason.Expired
  "session_revoked" -> SignOutReason.Revoked
  else -> if (field("dpopFailureReason") == "time_window") SignOutReason.ClockSkew else SignOutReason.Refused
}

private fun HttpResponse.field(name: String): String? {
  val reader = JsonReader(body)
  try {
    reader.beginObject()
    while (true) {
      val key = reader.nextKeyString() ?: return null
      if (key == name) return reader.readStringOrNull()
      reader.skipValue()
    }
  } catch (_: WireFault) {
    return null
  }
}
