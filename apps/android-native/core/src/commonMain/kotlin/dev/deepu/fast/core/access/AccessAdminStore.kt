package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

data class MachineAccess(
  val id: EnvironmentId,
  val name: String,
  val registered: Boolean,
  val grant: AccessGrant? = null,
  val clients: List<ClientSession> = emptyList(),
  val links: List<PendingLink> = emptyList(),
  val shares: List<SharedConversation>? = null,
  val inspecting: Boolean = false,
  val busy: Boolean = false,
  val error: String? = null,
  val pairing: PairingSecret? = null,
  val guest: GuestSecret? = null,
  internal val disclosure: Int = 0,
) {
  fun isCurrent(client: ClientSession) = client.current || client.id == grant?.sessionId
}

private class Denied : Exception()

private suspend fun AccessHost.request(path: String, body: String? = null): String {
  val request = HttpRequest(
    if (body == null) "GET" else "POST", "${origin.value}/api/auth/$path",
    body = body, contentType = if (body == null) null else "application/json",
  )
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
  private var generation: Job? = null
  private var active = emptyMap<EnvironmentId, AccessHost>()

  fun open() {
    if (generation != null) return
    val machines = hosts()
    active = machines.associateBy { it.id }
    require(active.size == machines.size)
    val owner = SupervisorJob(scope.coroutineContext[Job])
    generation = owner
    model.value = active.mapValues { (_, host) -> MachineAccess(host.id, host.name, host.registration != null) }
    for (host in machines) (scope + owner).launch {
      val grant = try {
        AccessWire.session(host.request("session"))
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        change(owner, host.id) { it.copy(error = "Couldn’t verify this session. Refresh to try again.") }
        return@launch
      }
      change(owner, host.id) { it.copy(grant = grant, inspecting = grant.canInspect) }
      if (grant.canInspect) launch stream@{
        var snapshot: AccessSnapshot? = null
        try {
          host.rpc.events().collect { raw ->
            val next = AccessWire.event(raw, snapshot)
            snapshot = next
            change(owner, host.id) { current ->
              if (current.grant !== grant) return@change current
              current.copy(
                inspecting = false,
                clients = next.clients.sortedWith(compareByDescending<ClientSession> { it.current }.thenByDescending { it.connected }.thenByDescending { it.issuedAt }),
                links = next.links.sortedByDescending { it.createdAt },
                pairing = current.pairing?.takeIf { secret -> next.links.any { it.id == secret.id } },
              )
            }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          change(owner, host.id) { MachineAccess(it.id, it.name, it.registered, error = "Couldn’t read access updates. Refresh to retry.") }
          return@stream
        }
        change(owner, host.id) { MachineAccess(it.id, it.name, it.registered, error = "Access updates stopped. Refresh to reconnect.") }
      }
      if (Permission.Read in grant.effective) {
        try {
          val shares = AccessWire.shares(host.rpc.call("guestShare.list", "{}"))
          change(owner, host.id) { if (it.grant == null) it else it.copy(shares = shares) }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          change(owner, host.id) { it.copy(error = "Couldn’t load shared conversations. Refresh to retry.") }
        }
      }
    }
  }

  fun exit() {
    generation?.cancel()
    generation = null
    active = emptyMap()
    model.value = emptyMap()
  }

  fun refresh() {
    if (generation == null) return
    exit()
    open()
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
    val host = active[id] ?: return
    val current = model.value[id] ?: return
    if (current.busy || !owner.isActive) return
    val grant = current.grant
    if (grant == null || !grant.canManage || !allowed(current, grant)) {
      change(owner, id) { it.copy(error = "Access is restricted or has changed. Refresh to check permissions.") }
      return
    }
    change(owner, id) { it.copy(busy = true, error = null, pairing = null, guest = null) }
    (scope + owner).launch {
      try {
        val result = host.action()
        change(owner, id) {
          if (it.grant !== grant) return@change it
          val next = result(it).copy(busy = false)
          if (it.disclosure == current.disclosure) next else next.copy(pairing = null, guest = null)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        change(owner, id) {
          if (e is Denied || e is RpcFailed && e.errorTag == "EnvironmentAuthorizationError") {
            MachineAccess(it.id, it.name, it.registered, error = "Permission denied. Refresh to verify access.")
          } else it.copy(busy = false, error = "Couldn’t confirm the change. Refresh before trying again.")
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

  fun revokeLink(id: EnvironmentId, linkId: String) = mutate(id, { machine, _ ->
    machine.links.any { it.id == linkId } || machine.pairing?.id == linkId
  }) {
    check(AccessWire.revoked(request("pairing-links/revoke", JsonWriter.encodeStringMap(mapOf("id" to linkId)))))
    return@mutate { it.copy(links = it.links.filterNot { link -> link.id == linkId }) }
  }

  fun revokeClient(id: EnvironmentId, sessionId: String) = mutate(id, { machine, _ ->
    machine.clients.any { it.id == sessionId && !machine.isCurrent(it) }
  }) {
    check(AccessWire.revoked(request("clients/revoke", JsonWriter.encodeStringMap(mapOf("sessionId" to sessionId)))))
    return@mutate { it.copy(clients = it.clients.filterNot { client -> client.id == sessionId }) }
  }

  fun createGuest(id: EnvironmentId, threadId: ThreadId, title: String, replacing: String? = null) =
    mutate(id, { machine, grant ->
      grant.canShare && threadId.value.isNotBlank() && machine.shares != null &&
        machine.shares.find { it.threadId == threadId }?.shareId == replacing
    }) {
      val raw = rpc.call("guestShare.create", JsonWriter.encodeStringMap(mapOf("threadId" to threadId.value)))
      val secret = AccessWire.guest(raw, threadId, title)
      return@mutate { it.copy(guest = secret, shares = it.shares.orEmpty().filterNot { item -> item.threadId == threadId } + secret.share) }
    }

  fun stopGuest(id: EnvironmentId, share: SharedConversation) = mutate(id, { machine, grant ->
    grant.canStop && share in machine.shares.orEmpty()
  }) {
    AccessWire.dispatched(rpc.call("orchestration.dispatchCommand", AccessWire.close(share, newId())))
    val shares = AccessWire.shares(rpc.call("guestShare.list", "{}"))
    return@mutate { it.copy(shares = shares) }
  }

  fun deregister(id: EnvironmentId) = mutate(id, { machine, _ -> machine.registered }) {
    val link = requireNotNull(registration)
    check(link.environmentId == id && link.deregister())
    return@mutate { it.copy(registered = false) }
  }
}
