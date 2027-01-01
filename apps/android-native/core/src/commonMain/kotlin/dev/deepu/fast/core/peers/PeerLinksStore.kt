package dev.deepu.fast.core.peers

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class PeerLinksState(
  val host: AdminHost? = null,
  val links: List<PeerLink> = emptyList(),
  val requests: List<PeerRequest> = emptyList(),
  val busy: Boolean = false,
  val problem: AdminProblem? = null,
) {
  val canWrite get() = host != null && host.connection != null && host.canRead && host.canWritePeers &&
    host.canOperate && !busy && (problem == null || problem == AdminProblem.Failed)
}

fun T3Core.peerLinksStore(scope: CoroutineScope, ref: ThreadRef): PeerLinksStore {
  return PeerLinksStore(scope, adminHost(ref.environmentId)) { host ->
    host.liveThread(ref.threadId).map { state ->
      if (state == null) emptyList()
      else buildList {
        for (page in state.timeline.pages) for (index in 0 until page.size) {
          if (!page.isLocalAt(index) || page.sourceAt(index) != ref.threadId.value) continue
          val request = (state.items[page.itemIdAt(index)] as? TurnItem.LinkRequest)?.pending ?: continue
          if (request.threadId == ref.threadId) add(request)
        }
      }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
  }
}

class PeerLinksStore(
  private val scope: CoroutineScope,
  private val hosts: Flow<AdminHost?>,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
  private val pending: (AdminHost) -> Flow<List<PeerRequest>> = { flowOf(emptyList()) },
) {
  private val model = MutableStateFlow(PeerLinksState())
  val state = model.asStateFlow()
  private var observer: Job? = null
  private var action: Job? = null
  private var token = 0L
  private val answered = mutableSetOf<PeerRequest>()

  fun open(): Long {
    token++
    if (observer != null) return token
    observer = scope.launch {
      hosts.collectLatest { host ->
        action?.cancel()
        answered.clear()
        val problem = when {
          host == null || host.connection == null -> AdminProblem.Offline
          !host.canRead || !host.canReadPeers -> AdminProblem.Denied
          else -> null
        }
        model.value = PeerLinksState(host, problem = problem)
        if (host != null && problem == null) {
          refresh()
          pending(host).collect { items ->
            ensureActive()
            answered.retainAll(items.toSet())
            model.update { it.copy(requests = items.filterNot(answered::contains)) }
          }
        }
      }
    }
    return token
  }

  fun exit(token: Long = this.token) {
    if (token != this.token) return
    observer?.cancel()
    observer = null
    action?.cancel()
    action = null
    answered.clear()
    model.value = PeerLinksState()
  }

  fun refresh() = run(write = false) { load(it) }

  private suspend fun load(connection: AdminConnection) {
    val reply = connection.call("peerLinks.list", "{}")
    val links = withContext(decode) { readLinks(reply) }
    currentCoroutineContext().ensureActive()
    model.update { it.copy(links = links) }
  }

  fun deny(request: PeerRequest) = answer(request, """{"type":"decline"}""", refreshLinks = false)

  fun approve(request: PeerRequest, peer: PeerLink) {
    if (!current(peer) || peer.status == PeerStatus.Expired || request.environmentId?.let { it != peer.id } == true) return
    answer(request, obj("type" to quote("use-existing"), "environmentId" to quote(peer.id.value)))
  }

  fun approve(request: PeerRequest, address: String, access: PeerAccess, pairingCode: String) {
    val url = peerAddress(address.trim()) ?: return
    if (!validCode(pairingCode) || !canGrant(access)) return
    answer(request, buildMap {
      put("type", quote("link"))
      put("urls", "[${quote(url)}]")
      put("access", quote(access.wire))
      put("pairingCode", quote(pairingCode.trim()))
      request.environmentId?.let { put("environmentId", quote(it.value)) }
    }.json())
  }

  private fun answer(request: PeerRequest, answer: String, refreshLinks: Boolean = true) {
    if (model.value.requests.none { it === request }) return
    run { connection ->
      connection.call("peerLinks.answerRequest", request.answer(answer))
      currentCoroutineContext().ensureActive()
      answered.add(request)
      model.update { it.copy(requests = it.requests - request) }
      if (refreshLinks) load(connection)
    }
  }

  fun relink(peer: PeerLink, pairingCode: String) {
    if (!current(peer) || peer.status != PeerStatus.Expired || peer.urls.isEmpty() ||
      !validCode(pairingCode) || !canGrant(peer.access)) return
    run { connection ->
      val reply = connection.call("peerLinks.link", peer.relinkPayload(pairingCode.trim())).fields("environmentId", "access")
      if (reply.required("environmentId") != peer.id.value || reply.required("access") != peer.access.wire)
        throw AdminFailure(AdminProblem.Unconfirmed)
      load(connection)
    }
  }

  fun pairClient(peer: PeerLink, consume: suspend (EnvironmentId, List<String>, String) -> Unit) =
    pair(peer, null, consume)

  fun pairLink(peer: PeerLink, access: PeerAccess, consume: suspend (EnvironmentId, List<String>, String) -> Unit) =
    pair(peer, access, consume)

  private fun pair(peer: PeerLink, access: PeerAccess?, consume: suspend (EnvironmentId, List<String>, String) -> Unit) {
    if (!current(peer) || peer.status != PeerStatus.Reachable || peer.access != PeerAccess.Full ||
      access != null && !canGrant(access)) return
    run { connection ->
      val method = if (access == null) "peerLinks.pairClient" else "peerLinks.pairLink"
      val payload = buildMap {
        put("environmentId", quote(peer.id.value))
        access?.let { put("access", quote(it.wire)) }
      }.json()
      val reply = connection.call(method, payload).fields()
      currentCoroutineContext().ensureActive()
      val code = reply.pairingCode(peer)
      val urls = reply.urls().filter { it in peer.urls }
      if (urls.isEmpty()) throw AdminFailure(AdminProblem.Invalid)
      consume(peer.id, urls, code)
    }
  }

  private fun current(peer: PeerLink) = model.value.links.any { it === peer }
  private fun validCode(code: String) = code.trim().length in 1..16384 && code.none { it.isISOControl() }
  private fun canGrant(access: PeerAccess) = access != PeerAccess.Full || model.value.host?.canGrantFullAccess == true

  private fun run(write: Boolean = true, block: suspend (AdminConnection) -> Unit) {
    val state = model.value
    val host = state.host ?: return
    val connection = host.connection ?: return
    if (!scope.isActive || state.busy || !host.canRead || !host.canReadPeers || write && !state.canWrite) return
    model.value = state.copy(busy = true, problem = null)
    action = scope.launch {
      val problem = try {
        block(connection)
        null
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (failure: Exception) {
        (failure as? AdminFailure)?.problem ?: AdminProblem.Invalid
      }
      ensureActive()
      model.update { it.copy(busy = false, problem = problem) }
    }
  }
}
