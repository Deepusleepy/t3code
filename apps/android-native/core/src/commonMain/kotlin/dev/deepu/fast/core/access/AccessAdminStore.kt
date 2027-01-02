package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

data class MachineAccess(
  val id: EnvironmentId,
  val name: String,
  val registration: ServerRegistration?,
  val grant: AccessGrant? = null,
  val clients: List<ClientSession> = emptyList(),
  val links: List<PendingLink> = emptyList(),
  val shares: List<SharedConversation>? = null,
  val sharingEnabled: Boolean? = null,
  val inspecting: Boolean = false,
  val busy: Boolean = false,
  val error: String? = null,
  val pairing: PairingSecret? = null,
  val guest: GuestSecret? = null,
  internal val disclosure: Int = 0,
) {
  val registered get() = registration != null

  internal fun withShare(threadId: ThreadId, share: SharedConversation?) =
    copy(shares = shares.orEmpty().filterNot { it.threadId == threadId } + listOfNotNull(share), guest = null)

  fun isCurrent(client: ClientSession) = client.current || client.id == grant?.sessionId
}

private class Denied : Exception()

private fun Exception.denied() = this is Denied || this is RpcFailed && errorTag == "EnvironmentAuthorizationError"

private const val LINK_LIFETIME_MS = 24 * 60 * 60 * 1000L

@OptIn(ExperimentalTime::class)
private fun now() = Clock.System.now().toEpochMilliseconds()

private suspend fun AccessHost.sharingEnabled() =
  cachedSharingEnabled?.invoke() ?: AccessWire.sharingEnabled(rpc.call("server.getConfig", "{}"))

private suspend fun AccessHost.activeShare(threadId: ThreadId): SharedConversation? {
  val payload = """{"threadId":${JsonWriter.quote(threadId.value)},"fields":[]}"""
  val raw = rpc.call("orchestration.getThreadProjection", payload)
  return AccessWire.share(raw, threadId)?.takeUnless { it.expiresAt != null && it.expiresAt <= now() }
}

private suspend fun AccessHost.shares(): List<SharedConversation> = coroutineScope {
  val request = HttpRequest(
    "GET", "${origin.value}/api/orchestration/shell?compactShell=1&compactIds=1",
    listOf(SubscribeWire.PROTOCOL_HEADER to ORCHESTRATION_PROTOCOL.toString()),
  )
  val shell = ShellStreamCodec().decodeArchived(checked(request))
  val since = now() - LINK_LIFETIME_MS
  val recent = buildList {
    shell.threads.forEach { if (it.updatedAt.epochMs > since) add(it.id) }
  }
  recent.chunked(4).flatMap { batch -> batch.map { async { activeShare(it) } }.awaitAll().filterNotNull() }
}

private suspend fun AccessHost.request(path: String, body: String? = null): String {
  val request = HttpRequest(
    if (body == null) "GET" else "POST", "${origin.value}/api/auth/$path",
    body = body, contentType = if (body == null) null else "application/json",
  )
  return checked(request)
}

private suspend fun AccessHost.checked(request: HttpRequest): String {
  val response = authenticatedHttp.execute(request)
  if (response.code == 401 || response.code == 403) throw Denied()
  check(response.code in 200..299)
  return response.body
}

@OptIn(ExperimentalUuidApi::class)
class AccessAdminStore(
  private val scope: CoroutineScope,
  private val hosts: () -> List<AccessHost>,
  private val newId: () -> String = { Uuid.random().toString() },
) {
  private val model = MutableStateFlow<Map<EnvironmentId, MachineAccess>>(emptyMap())
  val state = model.asStateFlow()
  private class Observer(val host: AccessHost, val job: Job)

  @Volatile private var generation: Job? = null
  private var active = emptyMap<EnvironmentId, Observer>()
  private var users = 0
  private var focus: ThreadRef? = null

  fun open(thread: ThreadRef? = null) {
    users++
    if (users == 1) {
      focus = thread
      refresh()
    } else if (focus != null && focus != thread) {
      focus = null
      refresh()
    }
  }

  fun refresh() {
    if (users == 0) return
    generation?.cancel()
    val thread = focus
    val machines = hosts().filter { thread == null || thread.environmentId == it.id }
    val owner = SupervisorJob(scope.coroutineContext[Job])
    active = machines.associate { it.id to Observer(it, SupervisorJob(owner)) }
    require(active.size == machines.size)
    generation = owner
    model.value = machines.associate { it.id to MachineAccess(it.id, it.name, it.registration) }
    for (observer in active.values) (scope + observer.job).launch {
      val host = observer.host
      val grant = try {
        AccessWire.session(host.request("session"))
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        change(owner, host.id) { it.copy(error = "Couldn’t verify this session. Refresh to try again.") }
        return@launch
      }
      val inspect = grant.canInspect && thread == null
      change(owner, host.id) { it.copy(grant = grant, inspecting = inspect) }
      if (inspect) launch stream@{
        var snapshot: AccessSnapshot? = null
        try {
          host.rpc.events().collect { raw ->
            val next = AccessWire.event(raw, snapshot)
            if (next === snapshot) return@collect
            snapshot = next
            change(owner, host.id) { current ->
              if (current.grant !== grant) return@change current
              current.copy(
                inspecting = false,
                clients = next.clients.sortedWith(compareByDescending<ClientSession> { it.current }.thenByDescending { it.connected }.thenByDescending { it.issuedAt }),
                links = next.links.sortedByDescending { it.createdAt },
                pairing = current.pairing?.takeUnless { secret ->
                  secret.id == next.removedLink || current.links.any { it.id == secret.id } && next.links.none { it.id == secret.id }
                },
              )
            }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          change(owner, host.id) { MachineAccess(it.id, it.name, it.registration, error = "Couldn’t read access updates. Refresh to retry.") }
          return@stream
        }
        change(owner, host.id) { MachineAccess(it.id, it.name, it.registration, error = "Access updates stopped. Refresh to reconnect.") }
      }
      if (Permission.Read in grant.effective) {
        try {
          val shares = if (thread == null) host.shares() else listOfNotNull(host.activeShare(thread.threadId))
          change(owner, host.id) { if (it.grant !== grant) it else it.copy(shares = shares) }
          if (grant.canShare) {
            val enabled = host.sharingEnabled()
            change(owner, host.id) { if (it.grant !== grant) it else it.copy(sharingEnabled = enabled) }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          if (e.denied()) deny(owner, observer)
          else change(owner, host.id) { it.copy(error = "Couldn’t check guest access. Refresh to retry.") }
        }
      }
    }
  }

  fun exit() {
    if (users == 0) return
    users--
    if (users > 0) return
    generation?.cancel()
    generation = null
    active = emptyMap()
    model.value = emptyMap()
  }

  private fun deny(owner: Job, observer: Observer) {
    observer.job.cancel()
    change(owner, observer.host.id) {
      MachineAccess(it.id, it.name, it.registration, error = "Permission denied. Refresh to verify access.")
    }
  }

  private fun change(owner: Job, id: EnvironmentId, update: (MachineAccess) -> MachineAccess) {
    model.update { all ->
      val current = all[id]
      if (current == null || generation !== owner || !owner.isActive) all else all + (id to update(current))
    }
  }

  fun dismiss(id: EnvironmentId) {
    val owner = generation ?: return
    change(owner, id) { it.copy(pairing = null, guest = null, disclosure = it.disclosure + 1) }
  }

  private fun mutate(
    id: EnvironmentId,
    allowed: (MachineAccess, AccessGrant) -> Boolean,
    action: suspend AccessHost.() -> (MachineAccess) -> MachineAccess,
  ) {
    val owner = generation ?: return
    val observer = active[id] ?: return
    val current = model.value[id] ?: return
    if (current.busy || !owner.isActive) return
    val grant = current.grant
    if (grant == null || !allowed(current, grant)) {
      change(owner, id) { it.copy(error = "Access is restricted or has changed. Refresh to check permissions.") }
      return
    }
    change(owner, id) { it.copy(busy = true, error = null, guest = null) }
    (scope + observer.job).launch {
      try {
        val result = observer.host.action()
        change(owner, id) {
          if (it.grant !== grant) return@change it
          val next = result(it).copy(busy = false)
          if (it.disclosure == current.disclosure) next else next.copy(pairing = null, guest = null)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (e.denied()) deny(owner, observer)
        else change(owner, id) {
          if (it.grant !== grant) it else it.copy(busy = false, error = "Couldn’t confirm the change. Refresh before trying again.")
        }
      }
    }
  }

  fun mint(id: EnvironmentId, scopes: Set<Permission>) {
    val selected = scopes.toSet()
    mutate(id, { _, grant -> grant.allows(selected) }) {
      val secret = AccessWire.credential(request("pairing-token", AccessWire.mint(selected)), pairingEndpoint)
      return@mutate { it.copy(pairing = secret) }
    }
  }

  fun revokeLink(id: EnvironmentId, linkId: String) = mutate(id, { machine, grant ->
    grant.canManage && (machine.links.any { it.id == linkId } || machine.pairing?.id == linkId)
  }) {
    check(AccessWire.revoked(request("pairing-links/revoke", JsonWriter.encodeStringMap(mapOf("id" to linkId)))))
    return@mutate { current ->
      current.copy(
        links = current.links.filterNot { it.id == linkId },
        pairing = current.pairing?.takeUnless { it.id == linkId },
      )
    }
  }

  fun revokeClient(id: EnvironmentId, sessionId: String) = mutate(id, { machine, grant ->
    grant.canManage && machine.clients.any { it.id == sessionId && !machine.isCurrent(it) }
  }) {
    check(AccessWire.revoked(request("clients/revoke", JsonWriter.encodeStringMap(mapOf("sessionId" to sessionId)))))
    return@mutate { it.copy(clients = it.clients.filterNot { client -> client.id == sessionId }) }
  }

  fun createGuest(id: EnvironmentId, threadId: ThreadId, title: String, replacing: String? = null) =
    mutate(id, { machine, grant ->
      grant.canShare && machine.sharingEnabled == true && threadId.value.isNotBlank() && machine.shares != null &&
        machine.shares.find { it.threadId == threadId }?.shareId == replacing
    }) {
      if (!sharingEnabled()) return@mutate {
        it.copy(sharingEnabled = false, error = "Guest links require Labs and T3 Connect.")
      }
      val latest = activeShare(threadId)
      if (latest?.shareId != replacing) return@mutate changedShare(threadId, latest)
      val raw = rpc.call("guestShare.create", JsonWriter.encodeStringMap(mapOf("threadId" to threadId.value)))
      val secret = AccessWire.guest(raw, threadId, title)
      return@mutate { it.withShare(threadId, secret.share).copy(guest = secret) }
    }

  fun stopGuest(id: EnvironmentId, share: SharedConversation) = mutate(id, { machine, grant ->
    grant.canStop && share in machine.shares.orEmpty()
  }) {
    val latest = activeShare(share.threadId)
    if (latest?.shareId != share.shareId) return@mutate changedShare(share.threadId, latest)
    AccessWire.dispatched(rpc.call("orchestration.dispatchCommand", AccessWire.close(share.threadId, newId())))
    val remaining = activeShare(share.threadId)
    check(remaining?.shareId != share.shareId)
    if (remaining != null) return@mutate changedShare(share.threadId, remaining)
    return@mutate { it.withShare(share.threadId, null) }
  }

  private fun changedShare(threadId: ThreadId, latest: SharedConversation?): (MachineAccess) -> MachineAccess = {
    it.withShare(threadId, latest).copy(error = "Guest access changed. Review the current link before trying again.")
  }

  fun verifyRegistration(link: ServerRegistration, http: CloudHttp, version: String) =
    mutate(link.environmentId, { machine, grant -> grant.canManage && machine.registration === link }) {
      if (!link.matchesRegistration(http, version)) return@mutate {
        it.copy(error = "This server was removed or linked again. Refresh T3 Connect and check the link.")
      }
      return@mutate { it }
    }
}
