package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.ProofKeyLost
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.credential
import dev.deepu.fast.core.auth.exchangeRequest
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.persist.SelectionWithdrawn
import dev.deepu.fast.core.persist.UserStore
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun ProofKeys.connectMarker(id: EnvironmentId, user: String) = "connect." + digest("${user.length}:$user${id.value}")

sealed interface CloudDial {
  class Connected internal constructor(
    val credential: Credential,
    val descriptor: EnvironmentDescriptor,
    internal val approvedAtMs: Long,
  ) : CloudDial

  data class Pending(val verificationCode: String, val expiresAtMs: Long) : CloudDial
  data object Revoked : CloudDial
}

@OptIn(ExperimentalAtomicApi::class)
class CloudAccountEngine(
  private val http: CloudHttp,
  private val vault: SecretVault,
  private val keys: ProofKeys,
  private val nowMs: () -> Long,
  private val newId: () -> String,
  appVersion: String,
  packageName: String,
) {
  constructor(http: CloudHttp, vault: SecretVault, keys: ProofKeys, nowMs: () -> Long, newId: () -> String, appVersion: String) :
    this(http, vault, keys, nowMs, newId, appVersion, "dev.deepu.fast")

  var cellular: () -> Boolean = { false }
  var slowLink: () -> Boolean = { false }
  var shellHttp: ShellHttp? = null

  private val clerk = ClerkClient(http, vault, nowMs, appVersion, packageName)
  private val lifecycle = Mutex()
  private val aliasRef = CredentialRef("connect.key")
  private val active = MutableStateFlow<Session?>(null)

  private class Session(val relay: RelayClient, val alias: String) {
    val life = Job()
    val discovery = Mutex()
    val machines = MutableStateFlow<Map<EnvironmentId, Machine>?>(null)
  }

  private class Tunnel(
    val access: CloudDial.Connected? = null,
    val pending: Bootstrap? = null,
    val failedGeneration: Long? = null,
    val approval: Any = Any(),
    val life: Job = Job(),
  )

  private class Machine(val link: CloudEnvironment) {
    val life = Job()
    val dial = Mutex()
    val tunnel = MutableStateFlow(Tunnel())
    val resuming = AtomicBoolean(false)
    val networkGeneration = AtomicLong(0L)
    val failed get() = tunnel.value.failedGeneration == networkGeneration.load()
    val access get() = tunnel.value.access

    fun invalidate(observed: Tunnel, failedGeneration: Long? = null): Boolean {
      while (true) {
        val current = tunnel.value
        if (current.approval !== observed.approval) return false
        if (failedGeneration != null && failedGeneration != networkGeneration.load()) return false
        if (tunnel.compareAndSet(current, Tunnel(failedGeneration = failedGeneration, approval = current.approval))) {
          current.life.cancel()
          return true
        }
      }
    }

    fun endpoint() = access?.credential?.origin?.let { Origin.parse(it) } ?: tunnel.value.pending?.origin ?: link.origin
  }

  val account: CloudAccount? get() = active.value?.relay?.account

  val pendingSignIn get() = clerk.pending

  fun onSessionEnd(account: CloudAccount, notify: () -> Unit): DisposableHandle? {
    val current = active.value
    if (current == null || current.relay.account != account) {
      notify()
      return null
    }
    return current.life.invokeOnCompletion { notify() }
  }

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
    val key = try {
      keys.load(alias)
    } catch (_: ProofKeyLost) {
      runCatching { keys.delete(alias) }
      null
    } ?: keys.create(alias)
    active.value = Session(RelayClient(http, clerk, result, keys, key, nowMs, newId), alias)
  }

  private suspend fun deleteKey() {
    val alias = vault.read(aliasRef) ?: return
    require(alias.startsWith("connect."))
    keys.delete(alias)
    vault.delete(aliasRef)
  }

  fun invalidateAccess() {
    active.getAndUpdate { null }?.life?.cancel()
  }

  suspend fun signOut(saved: Collection<ConnectRoute> = emptyList()): ConnectPlan {
    val remove = lifecycle.withLock {
      invalidateAccess()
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
    val current = active.value ?: throw CloudFailure(401, "auth_invalid")
    return try {
      current.life.bound { current.block() }
    } finally {
      if (clerk.account != current.relay.account && active.compareAndSet(current, null)) current.life.cancel()
    }
  }

  suspend fun discover(): List<CloudEnvironment> = session {
    discovery.withLock {
      val previous = machines.value.orEmpty()
      val links = relay.environments().associateBy { it.id }
      val next = links.mapValues { (id, link) ->
        previous[id]?.takeIf { it.link.origin == link.origin && it.link.linkedAtMs == link.linkedAtMs } ?: Machine(link)
      }
      val installed = machines.updateAndGet { current ->
        if (current == previous) next else next.filterKeys { it !in previous || current?.containsKey(it) == true }
      }.orEmpty()
      for ((id, old) in previous) if (installed[id] !== old) old.life.cancel()
      installed.keys.map { links.getValue(it) }
    }
  }

  internal fun marker(id: EnvironmentId, user: String) = keys.connectMarker(id, user)

  fun selected(link: CloudEnvironment, selections: Map<String, Long>): Boolean {
    val user = account?.userId ?: return false
    return UserStore.selected(selections, link.id, marker(link.id, user), link.linkedAtMs)
  }

  fun staleSelections(links: List<CloudEnvironment>, selections: Map<String, Long>): Map<String, Long> {
    if (selections.isEmpty()) return emptyMap()
    val user = account?.userId ?: return emptyMap()
    val live = links.associate { UserStore.resumeKey(it.id, marker(it.id, user)) to it.linkedAtMs }
    return selections.filter { (key, value) -> key !in live || value != 0L && live[key] != value }
  }

  suspend fun resume(access: CloudDial.Connected, attach: suspend (CloudDial.Connected) -> Unit): Boolean {
    val machine = active.value?.machines?.value?.get(access.credential.environmentId) ?: return false
    if (machine.access !== access || !machine.resuming.compareAndSet(false, true)) return false
    return try {
      attach(access)
      true
    } catch (_: SelectionWithdrawn) {
      false
    } finally {
      machine.resuming.store(false)
    }
  }

  internal fun resuming(id: EnvironmentId) = active.value?.machines?.value?.get(id)?.resuming?.load() == true

  internal fun networkChanged(id: EnvironmentId) {
    active.value?.machines?.value?.get(id)?.networkGeneration?.incrementAndFetch()
  }

  internal fun networkGeneration(id: EnvironmentId) = active.value?.machines?.value?.get(id)?.networkGeneration?.load()

  internal fun tunnelFirst(id: EnvironmentId) =
    cellular() && active.value?.machines?.value?.get(id)?.failed == false

  fun plan(saved: Collection<ConnectRoute>, cellular: Boolean = this.cellular()): ConnectPlan {
    val current = active.value ?: return ConnectPlanner.signOut(saved)
    val machines = checkNotNull(current.machines.value) { "Discovery has not completed" }
    val links = machines.values.map { it.link.copy(origin = it.endpoint()) }
    val failures = machines.filterValues { it.failed }.keys
    return ConnectPlanner.reconcile(saved, current.relay.account, links, cellular, failures)
  }

  suspend fun requests() = session { relay.requests() }
  suspend fun approve(request: HostRequest) = session { relay.decide(request, true) }
  suspend fun reject(request: HostRequest) = session { relay.decide(request, false) }

  private suspend fun <T> machine(id: EnvironmentId, block: suspend Session.(Machine) -> T): T = session {
    val machine = checkNotNull(machines.value?.get(id)) { "Environment is no longer linked" }
    try {
      machine.life.bound { block(machine) }
    } finally {
      if (machines.value?.get(id) !== machine) machine.life.cancel()
    }
  }

  private fun Session.relayFailure(machine: Machine, observed: Tunnel, generation: Long, failure: CloudFailure): Boolean {
    val missing = failure.reason == "environment_link_not_found"
    val refused = missing || failure.status == 401 || failure.code == "auth_invalid" ||
      (failure.status == 403 && !failure.endpointFailure)
    if (!refused && !failure.endpointFailure) return false
    if (machine.invalidate(observed, if (refused) null else generation) && missing) {
      val id = machine.link.id
      machines.update { if (it?.get(id) === machine) it - id else it }
    }
    return refused
  }

  suspend fun status(id: EnvironmentId) = machine(id) { machine ->
    val generation = machine.networkGeneration.load()
    val observed = machine.tunnel.value
    try {
      relay.status(id)
    } catch (failure: CloudFailure) {
      relayFailure(machine, observed, generation, failure)
      throw failure
    }
  }

  suspend fun headers(access: CloudDial.Connected, method: String, url: String) = listOf(
    "Authorization" to "DPoP ${access.credential.accessToken}",
    "DPoP" to proof(access, method, url, access.credential.accessToken),
  )

  internal suspend fun proof(access: CloudDial.Connected, method: String, url: String, token: String) = machine(access.credential.environmentId) { machine ->
    val credential = access.credential
    val origin = credential.origin
    require(url.startsWith("$origin/") || url.startsWith("wss://" + origin.removePrefix("https://") + "/"))
    check(machine.access === access && credential.expiresAtEpochMs > nowMs())
    val proof = relay.proofs.sign(method, url, keys.digest(token))
    check(machine.access === access)
    proof
  }

  fun isCurrent(access: CloudDial.Connected): Boolean =
    active.value?.machines?.value?.get(access.credential.environmentId)?.access === access

  internal fun tunnelFailed(access: CloudDial.Connected, generation: Long) = invalidate(access, generation)

  suspend fun revoke(access: CloudDial.Connected) = invalidate(access, null)

  private fun invalidate(access: CloudDial.Connected, failedGeneration: Long?) {
    val machine = active.value?.machines?.value?.get(access.credential.environmentId) ?: return
    val current = machine.tunnel.value
    if (current.access === access) machine.invalidate(current, failedGeneration)
  }

  suspend fun connect(id: EnvironmentId, refresh: Boolean = false): CloudDial = machine(id) { machine ->
    machine.dial.withLock {
      val generation = machine.networkGeneration.load()
      val observed = machine.tunnel.value
      val prior = observed.access
      if (!refresh && prior != null && prior.credential.expiresAtEpochMs > nowMs() + 5000) return@withLock prior
      val grant = try {
        observed.pending?.takeIf { it.expiresAtMs > nowMs() } ?: relay.connect(id)
      } catch (outage: RelayUnavailable) {
        if (prior == null || !prior.descriptor.capability("connectSessionRenewal") ||
          nowMs() - prior.approvedAtMs !in 0 until 23 * 3600_000L) throw outage
        null
      } catch (failure: CloudFailure) {
        if (relayFailure(machine, observed, generation, failure)) return@withLock CloudDial.Revoked
        throw failure
      }
      redeem(machine, observed, generation, grant)
    }
  }

  private suspend fun Session.redeem(machine: Machine, observed: Tunnel, generation: Long, grant: Bootstrap?): CloudDial {
    val freshGrant = grant != null && grant !== observed.pending
    val renewal = if (grant == null) checkNotNull(observed.access) else null
    val origin = grant?.origin ?: checkNotNull(Origin.parse(checkNotNull(renewal).credential.origin))
    check(origin.scheme == "https" && origin.reachableFromDevice())
    val id = machine.link.id
    val attempt = if (observed.pending == null) observed else Tunnel(approval = observed.approval, life = observed.life)
    if (!machine.tunnel.compareAndSet(observed, attempt)) return CloudDial.Revoked
    try {
      val response = http.execute(HttpRequest("GET", "${origin.value}/.well-known/t3/environment"))
      val descriptor = EnvironmentDescriptor.decodeJson(response.checked().body)
      if (descriptor.environmentId != id.value || descriptor.orchestrationProtocolVersion != ORCHESTRATION_PROTOCOL) {
        if (observed.access == null || observed.access.credential.origin == origin.value) machine.invalidate(attempt, generation)
        throw HostMismatch()
      }
      val capable = descriptor.capability("connectSessionRenewal")
      val extra = when {
        renewal != null -> {
          if (!capable) throw RelayUnavailable()
          val token = attempt.life.bound { clerk.jwt(relay.account, template = false) }
          form("account_token" to token)
        }
        capable -> form("account_session" to relay.account.sessionId)
        else -> ""
      }
      val subject = grant?.credential ?: checkNotNull(renewal).credential.accessToken
      val request = exchangeRequest(origin, subject, relay.proofs, pairing = grant != null)
      if (grant != null) check(grant.expiresAtMs > nowMs())
      val body = if (extra.isEmpty()) request.body else "${request.body}&$extra"
      val start = nowMs()
      val reply = attempt.life.bound { http.execute(request.copy(body = body)) }
      val result = reply.checked().credential(id, origin, alias, start)
      check(result.expiresAtEpochMs > start)
      val connected = CloudDial.Connected(result, descriptor, renewal?.approvedAtMs ?: start)
      val next = if (freshGrant) Tunnel(connected) else Tunnel(connected, approval = attempt.approval, life = attempt.life)
      return if (machine.tunnel.compareAndSet(attempt, next)) connected else CloudDial.Revoked
    } catch (failure: CloudFailure) {
      if (failure.status == 403 && failure.code == "connect_approval_pending" && grant != null) {
        val next = if (freshGrant) Tunnel(pending = grant) else observed
        if (!machine.tunnel.compareAndSet(attempt, next)) return CloudDial.Revoked
        return CloudDial.Pending(deviceCode(relay.thumbprint), grant.expiresAtMs)
      }
      if (failure.status >= 500) machine.invalidate(attempt, generation)
      if (failure.status == 400 || failure.status == 401 || (failure.status == 403 && failure.code == null)) {
        machine.invalidate(attempt)
        return CloudDial.Revoked
      }
      throw failure
    } catch (failure: TransportUnreachable) {
      machine.invalidate(attempt, generation)
      throw failure
    }
  }
}

class HostMismatch : Exception("Connect host identity or protocol changed")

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
