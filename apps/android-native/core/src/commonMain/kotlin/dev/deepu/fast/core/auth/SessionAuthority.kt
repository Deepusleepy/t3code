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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
  private val ticketRoutes = mutableSetOf<Origin>()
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
    if (credential.environmentId != env || credential.origin != origin.value || credential.binding != TokenBinding.Dpop(ref.key)) signedOut(SignOutReason.Refused)
    val key = platform.proofKeys.load(ref.key) ?: signedOut(SignOutReason.KeyLost)
    return remember(credential, Proofs(key, platform.nowMs, platform.newId))
  }

  sealed interface Verified : HttpTransport {
    val unauthorized: Deferred<SessionModel.SignedOut>
    suspend fun upgrade(url: String, open: suspend (String, List<Pair<String, String>>) -> SessionPort): SessionPort
  }

  suspend fun verify(target: Origin, alternatives: Boolean = false, valid: () -> Boolean = { true }): Verified {
    if (!origin.allows(target)) throw Downgrade()
    lock.withLock {
      if (refusal.isCompleted) throw ConnectFailure(ConnectFailureKind.Unauthorized)
      current ?: load()
    }
    if (EnvironmentHttp(platform.http).discover(target).environmentId != env.value) throw WrongHost()
    return SignedRoute(target, alternatives, valid, identityVerified = true)
  }

  suspend fun route(target: Origin, alternatives: Boolean = false, valid: () -> Boolean = { true }): Verified {
    if (!origin.allows(target)) throw Downgrade()
    lock.withLock {
      if (refusal.isCompleted) throw ConnectFailure(ConnectFailureKind.Unauthorized)
      current ?: load()
    }
    return SignedRoute(target, alternatives, valid, identityVerified = false)
  }

  private inner class SignedRoute(
    private val target: Origin,
    private val alternatives: Boolean,
    private val valid: () -> Boolean,
    identityVerified: Boolean,
  ) : Verified {
    override val unauthorized get() = this@SessionAuthority.unauthorized
    private var identityConfirmed = identityVerified

    private suspend fun confirmIdentity() {
      if (identityConfirmed) return
      checkRoute()
      val descriptor =
        try {
          EnvironmentHttp(platform.http).discover(target)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          throw ConnectFailure(ConnectFailureKind.Unreachable)
        }
      if (descriptor.environmentId != env.value) throw WrongHost()
      identityConfirmed = true
    }

    private fun refused(reason: SignOutReason): Nothing {
      if (alternatives && reason == SignOutReason.Refused) throw ConnectFailure(ConnectFailureKind.Unreachable)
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

    private suspend fun access(rejected: Access? = null): Access = lock.withLock {
      if (refusal.isCompleted) throw ConnectFailure(ConnectFailureKind.Unauthorized)
      val active = current ?: load()
      if (active !== rejected && active.credential.expiresAtEpochMs - 60_000 > platform.nowMs()) return active
      val response = send(exchangeRequest(target, active.credential.accessToken, active.proofs, pairing = false))
      if (response.code == 401 || response.code == 403) {
        val reason = response.refusal()
        if (reason == SignOutReason.Refused) confirmIdentity()
        refused(reason)
      }
      if (response.code != 200) throw ConnectFailure(ConnectFailureKind.Unreachable)
      val next = try {
        response.credential(env, origin, ref.key, platform.nowMs())
      } catch (_: IllegalArgumentException) {
        confirmIdentity()
        refused(SignOutReason.Refused)
      } catch (_: WireFault) {
        confirmIdentity()
        refused(SignOutReason.Refused)
      }
      platform.vault.write(ref, Credential.encodeJson(next))
      remember(next, active.proofs)
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
      require(request.url.startsWith(target.value + "/"))
      suspend fun send(active: Access) = send(request.copy(headers = request.headers + active.headers(request.method, request.url)))
      return try {
        val active = access()
        val first = send(active)
        if (first.code != 401) return first
        val reason = first.refusal()
        if (reason == SignOutReason.Revoked || reason == SignOutReason.ClockSkew) signedOut(reason)
        val second = send(access(active))
        if (second.code == 401) {
          val secondReason = second.refusal()
          if (secondReason == SignOutReason.Refused) confirmIdentity()
          refused(secondReason)
        }
        second
      } catch (_: ProofKeyLost) {
        signedOut(SignOutReason.KeyLost)
      }
    }

    override suspend fun upgrade(url: String, open: suspend (String, List<Pair<String, String>>) -> SessionPort): SessionPort {
      require(url.startsWith(target.webSocketBase + "/"))
      try {
        if (target !in ticketRoutes) {
          val active = access()
          try {
            val headers = active.headers("GET", url)
            checkRoute()
            return open(url, headers)
          } catch (failure: ConnectFailure) {
            if (failure.kind != ConnectFailureKind.Unauthorized) throw failure
            confirmIdentity()
          }
        }
        val endpoint = target.value + "/api/auth/websocket-ticket"
        val rpc = execute(HttpRequest("POST", "$endpoint/rpc"))
        val response = if (rpc.code == 404) execute(HttpRequest("POST", endpoint)) else rpc
        if (response.code == 403) {
          confirmIdentity()
          refused(SignOutReason.Refused)
        }
        if (response.code != 200) throw ConnectFailure(ConnectFailureKind.Unreachable)
        val ticket = response.field("ticket")?.takeIf { it.isNotBlank() } ?: throw ConnectFailure(ConnectFailureKind.Unreachable)
        val proof = access().proofs.sign("GET", url, hash(ticket))
        val ticketUrl = url + "&wsTicket=" + PairingLinks.formEncode(ticket) + "&dpop=" + proof
        checkRoute()
        return open(ticketUrl, emptyList()).also { ticketRoutes.add(target) }
      } catch (_: ProofKeyLost) {
        signedOut(SignOutReason.KeyLost)
      } catch (failure: ConnectFailure) {
        if (failure.kind == ConnectFailureKind.Unauthorized && !refusal.isCompleted) {
          confirmIdentity()
          refused(SignOutReason.Refused)
        }
        throw failure
      }
    }
  }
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
