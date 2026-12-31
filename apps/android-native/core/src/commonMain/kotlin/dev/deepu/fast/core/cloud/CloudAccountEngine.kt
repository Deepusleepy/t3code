package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.credential
import dev.deepu.fast.core.auth.exchangeRequest
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface CloudDial {
  class Connected internal constructor(
    val credential: Credential,
    val descriptor: EnvironmentDescriptor,
    internal val approvedAtMs: Long,
  ) : CloudDial

  data class Pending(val verificationCode: String, val expiresAtMs: Long) : CloudDial
  data object Revoked : CloudDial
}

class CloudAccountEngine(
  private val http: CloudHttp,
  private val vault: SecretVault,
  private val keys: ProofKeys,
  private val nowMs: () -> Long,
  private val newId: () -> String,
  appVersion: String,
) {
  private val clerk = ClerkClient(http, vault, nowMs, appVersion)
  private val lifecycle = Mutex()
  private val aliasRef = CredentialRef("connect.key")
  private val active = MutableStateFlow<Session?>(null)

  private class Session(val relay: RelayClient, val alias: String) {
    val life = Job()
    val discovery = Mutex()
    val machines = MutableStateFlow<Map<EnvironmentId, Machine>?>(null)
  }

  private class Machine(val link: CloudEnvironment) {
    val life = Job()
    val dial = Mutex()
    val access = MutableStateFlow<CloudDial.Connected?>(null)
    val tunnelFailed = MutableStateFlow(false)
    val pending = MutableStateFlow<Bootstrap?>(null)

    fun clear() {
      access.value = null
      pending.value = null
    }

    fun endpoint() = access.value?.credential?.origin?.let { Origin.parse(it) } ?: pending.value?.origin ?: link.origin
  }

  val account: CloudAccount? get() = active.value?.relay?.account

  suspend fun restore(): CloudAccount? = lifecycle.withLock {
    val result = clerk.restore()
    if (result == null) deleteKey() else attach(result)
    result
  }

  suspend fun begin(email: String): SignIn = lifecycle.withLock { clerk.begin(email).also { attach(it) } }
  suspend fun prepareEmail(): SignIn = lifecycle.withLock { clerk.prepareEmail().also { attach(it) } }
  suspend fun verify(strategy: String, input: String): SignIn = lifecycle.withLock { clerk.verify(strategy, input).also { attach(it) } }

  private suspend fun attach(result: SignIn) {
    if (result !is CloudAccount || account == result) return
    val alias = "connect." + keys.digest(result.userId)
    val previous = vault.read(aliasRef)
    if (previous != alias) {
      deleteKey()
      vault.write(aliasRef, alias)
    }
    val key = keys.load(alias) ?: keys.create(alias)
    active.value = Session(RelayClient(http, clerk, result, keys, key, nowMs, newId), alias)
  }

  private suspend fun deleteKey() {
    val alias = vault.read(aliasRef) ?: return
    require(alias.startsWith("connect."))
    keys.delete(alias)
    vault.delete(aliasRef)
  }

  suspend fun signOut(saved: Collection<ConnectRoute> = emptyList()): ConnectPlan {
    val remove = lifecycle.withLock {
      val previous = active.value
      active.value = null
      previous?.life?.cancel()
      withContext(NonCancellable) {
        try {
          clerk.detach()
        } finally {
          deleteKey()
        }
      }
    }
    if (remove != null) {
      try {
        withTimeoutOrNull(5000) { http.execute(remove) }
      } catch (_: TransportUnreachable) {
      }
    }
    return ConnectPlanner.signOut(saved)
  }

  private suspend fun <T> session(block: suspend Session.() -> T): T {
    val current = checkNotNull(active.value) { "Sign in first" }
    return current.life.bound { current.block() }
  }

  suspend fun discover(): List<CloudEnvironment> = session {
    discovery.withLock {
      val links = relay.environments().associateBy { it.id }
      val previous = machines.value.orEmpty()
      val next = links.mapValues { (id, link) ->
        previous[id]?.takeIf { it.link == link } ?: Machine(link)
      }
      for ((id, old) in previous) if (next[id] !== old) old.life.cancel()
      machines.value = next
      links.values.toList()
    }
  }

  fun plan(saved: Collection<ConnectRoute>, cellular: Boolean = false): ConnectPlan {
    val current = checkNotNull(active.value)
    val machines = checkNotNull(current.machines.value) { "Discovery has not completed" }
    val links = machines.values.map { it.link.copy(origin = it.endpoint()) }
    val failures = machines.filterValues { it.tunnelFailed.value }.keys
    return ConnectPlanner.reconcile(saved, current.relay.account, links, cellular, failures)
  }

  suspend fun requests() = session { relay.requests() }
  suspend fun approve(request: HostRequest) = session { relay.decide(request, true) }
  suspend fun reject(request: HostRequest) = session { relay.decide(request, false) }

  private suspend fun <T> machine(id: EnvironmentId, block: suspend Session.(Machine) -> T): T = session {
    val machine = checkNotNull(machines.value?.get(id)) { "Environment is no longer linked" }
    machine.life.bound { block(machine) }
  }

  suspend fun status(id: EnvironmentId) = machine(id) { machine ->
    try {
      relay.status(id)
    } catch (failure: CloudFailure) {
      if (failure.refused()) machine.dial.withLock { machine.clear() }
      throw failure
    }
  }

  suspend fun headers(access: CloudDial.Connected, method: String, url: String) = machine(access.credential.environmentId) { machine ->
    val credential = access.credential
    val origin = credential.origin
    require(url.startsWith("$origin/") || url.startsWith("wss://" + origin.removePrefix("https://") + "/"))
    check(machine.access.value === access && credential.expiresAtEpochMs > nowMs())
    val proof = relay.proofs.sign(method, url, keys.digest(credential.accessToken))
    check(machine.access.value === access)
    listOf("Authorization" to "DPoP ${credential.accessToken}", "DPoP" to proof)
  }

  fun isCurrent(access: CloudDial.Connected): Boolean =
    active.value?.machines?.value?.get(access.credential.environmentId)?.access?.value === access

  fun tunnelFailed(access: CloudDial.Connected) {
    val machine = active.value?.machines?.value?.get(access.credential.environmentId) ?: return
    if (machine.access.value === access) machine.tunnelFailed.value = true
  }

  suspend fun revoke(access: CloudDial.Connected) {
    val machine = active.value?.machines?.value?.get(access.credential.environmentId) ?: return
    machine.dial.withLock {
      if (machine.access.compareAndSet(access, null)) machine.pending.value = null
    }
  }

  suspend fun connect(id: EnvironmentId, refresh: Boolean = false): CloudDial = machine(id) { machine ->
    machine.dial.withLock {
      val prior = machine.access.value
      if (!refresh && prior != null && prior.credential.expiresAtEpochMs > nowMs() + 5000) return@withLock prior
      try {
        val grant = machine.pending.value?.takeIf { it.expiresAtMs > nowMs() } ?: relay.connect(id)
        redeem(machine, grant, null)
      } catch (outage: RelayUnavailable) {
        if (prior == null || !prior.descriptor.capability("connectSessionRenewal") ||
          nowMs() - prior.approvedAtMs !in 0 until 23 * 3600_000L) throw outage
        redeem(machine, null, prior)
      } catch (failure: CloudFailure) {
        if (failure.refused()) {
          machine.clear()
          CloudDial.Revoked
        } else throw failure
      }
    }
  }

  private suspend fun Session.redeem(machine: Machine, grant: Bootstrap?, renewal: CloudDial.Connected?): CloudDial {
    val origin = grant?.origin ?: checkNotNull(Origin.parse(checkNotNull(renewal).credential.origin))
    check(origin.scheme == "https")
    val id = machine.link.id
    try {
      val response = http.execute(HttpRequest("GET", "${origin.value}/.well-known/t3/environment"))
      val descriptor = EnvironmentDescriptor.decodeJson(response.checked().body)
      check(descriptor.environmentId == id.value && descriptor.orchestrationProtocolVersion == ORCHESTRATION_PROTOCOL)
      val capable = descriptor.capability("connectSessionRenewal")
      val extra = when {
        renewal != null -> {
          check(capable)
          form("account_token" to clerk.jwt(relay.account, template = false))
        }
        capable -> form("account_session" to relay.account.sessionId)
        else -> ""
      }
      val subject = grant?.credential ?: checkNotNull(renewal).credential.accessToken
      val request = exchangeRequest(origin, subject, relay.proofs, pairing = grant != null)
      if (grant != null) check(grant.expiresAtMs > nowMs())
      machine.pending.value = null
      val body = if (extra.isEmpty()) request.body else "${request.body}&$extra"
      val start = nowMs()
      val result = http.execute(request.copy(body = body)).checked().credential(id, origin, alias, start)
      check(result.expiresAtEpochMs > start)
      machine.tunnelFailed.value = false
      return CloudDial.Connected(result, descriptor, renewal?.approvedAtMs ?: start).also { machine.access.value = it }
    } catch (failure: CloudFailure) {
      if (failure.status == 403 && failure.code == "connect_approval_pending" && grant != null) {
        machine.access.value = null
        machine.pending.value = grant
        return CloudDial.Pending(deviceCode(relay.thumbprint), grant.expiresAtMs)
      }
      if (failure.status >= 500) machine.tunnelFailed.value = true
      if (failure.status == 400 || failure.refused()) {
        machine.clear()
        return CloudDial.Revoked
      }
      throw failure
    } catch (failure: TransportUnreachable) {
      machine.tunnelFailed.value = true
      throw failure
    }
  }
}

private fun CloudFailure.refused() = status == 401 || status == 403 || reason == "environment_link_not_found"

private suspend fun <T> Job.bound(block: suspend () -> T): T = coroutineScope {
  val caller = coroutineContext.job
  val handle = invokeOnCompletion { caller.cancel(CancellationException("Connect membership ended")) }
  try {
    caller.ensureActive()
    block().also { caller.ensureActive() }
  } finally {
    handle.dispose()
  }
}

internal fun deviceCode(thumbprint: String) = buildString {
  for (character in thumbprint.take(8)) {
    if (length == 4) append('-')
    val index = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(character)
    append("23456789ABCDEFGHJKLMNPQRSTUVWXYZ"[index % 32])
  }
}
