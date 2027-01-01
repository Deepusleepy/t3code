package dev.deepu.fast.core.peers

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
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
  val outcome: PeerAnswer? = null,
) {
  val terminalFailure get() = outcome?.takeIf { it == PeerAnswer.Failed || it == PeerAnswer.Rejected }
  val visibleProblem get() = problem.takeIf { terminalFailure == null }
  val canWrite get() = host != null && host.connection != null && host.canWritePeers &&
    !busy && (problem == null || problem == AdminProblem.Failed)
}

fun T3Core.peerLinksStore(scope: CoroutineScope, environment: EnvironmentId) =
  PeerLinksStore(scope, adminHost(environment))

fun T3Core.peerLinksStore(scope: CoroutineScope, ref: ThreadRef): PeerLinksStore {
  return PeerLinksStore(scope, adminHost(ref.environmentId)) { host ->
    host.liveThread(ref.threadId).map { state ->
      if (state == null) emptyList()
      else buildList {
        for (page in state.timeline.pages) for (index in 0 until page.size) {
          if (!page.isLocalAt(index) || page.sourceAt(index) != ref.threadId.value) continue
          val request = state.items[page.itemIdAt(index)] as? TurnItem.LinkRequest ?: continue
          if (request.pending == null || request.pending.threadId == ref.threadId) add(request)
        }
      }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
  }
}

class PeerLinksStore(
  private val scope: CoroutineScope,
  private val hosts: Flow<AdminHost?>,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
  private val requests: (AdminHost) -> Flow<List<TurnItem.LinkRequest>> = { flowOf(emptyList()) },
) {
  private val model = MutableStateFlow(PeerLinksState())
  val state = model.asStateFlow()
  private var observer: Job? = null
  private var action: Job? = null
  private var token = 0L
  private val answered = mutableSetOf<ItemId>()
  private var latest = emptyList<TurnItem.LinkRequest>()

  fun open(): Long {
    token++
    if (observer != null) return token
    observer = scope.launch {
      hosts.collectLatest { host ->
        action?.cancel()
        answered.clear()
        latest = emptyList()
        val problem = when {
          host == null || host.connection == null -> AdminProblem.Offline
          !host.canReadPeers && !(host.canRead && host.canWritePeers) -> AdminProblem.Denied
          else -> null
        }
        model.value = PeerLinksState(host, problem = problem, outcome = model.value.terminalFailure)
        if (host != null && problem == null) {
          if (host.canReadPeers) refresh()
          if (!host.canRead) return@collectLatest
          requests(host).collect { items ->
            ensureActive()
            latest = items
            updateRequests()
          }
        }
      }
    }
    return token
  }

  private fun updateRequests() {
    var outcome: PeerAnswer? = null
    val pending = latest.mapNotNull { item ->
      val id = item.header.id
      if (id !in answered) return@mapNotNull item.pending
      PeerAnswer.from(item.linkStatus)?.let {
        answered.remove(id)
        outcome = it
      }
      null
    }
    model.update { it.copy(requests = pending, outcome = it.terminalFailure ?: outcome ?: it.outcome) }
  }

  fun exit(token: Long = this.token) {
    if (token != this.token) return
    observer?.cancel()
    observer = null
    action?.cancel()
    action = null
    answered.clear()
    latest = emptyList()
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
    if (!validCode(pairingCode)) return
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
      answered.add(request.itemId)
      updateRequests()
      if (refreshLinks && model.value.host?.canReadPeers == true) load(connection)
    }
  }

  fun relink(peer: PeerLink, pairingCode: String) {
    if (!current(peer) || peer.status != PeerStatus.Expired || peer.urls.isEmpty() ||
      !validCode(pairingCode)) return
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
  private fun canGrant(access: PeerAccess): Boolean {
    val host = model.value.host ?: return false
    return host.canRead && (access == PeerAccess.Read || host.canOperate) &&
      (access != PeerAccess.Full || host.canGrantFullAccess)
  }

  private fun run(write: Boolean = true, block: suspend (AdminConnection) -> Unit) {
    val state = model.value
    val host = state.host ?: return
    val connection = host.connection ?: return
    if (!scope.isActive || state.busy) return
    val permitted = if (write) state.canWrite else host.canReadPeers
    if (!permitted) return
    model.update { it.copy(busy = true, problem = null, outcome = if (write) null else it.terminalFailure) }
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
