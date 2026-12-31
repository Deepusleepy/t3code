package dev.deepu.fast.core.admin

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class AdminStore(
  private val scope: CoroutineScope,
  private val hosts: Flow<List<AdminHost>>,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
) {
  private val rows = MutableStateFlow<List<AdminRow>>(emptyList())
  val state = rows.asStateFlow()
  private val requests = mutableMapOf<Owner, Job>()
  private var observer: Job? = null
  private var page = AdminPage.Both

  fun open(page: AdminPage = AdminPage.Both) {
    if (observer != null && this.page == page) return
    exit()
    this.page = page
    observer = scope.launch {
      hosts.collect { current ->
        ensureActive()
        val previous = rows.value.associateBy { it.host.owner }
        for ((owner, row) in previous) {
          if (row.host !in current) requests.remove(owner)?.cancel()
        }
        rows.value = current.map { host ->
          previous[host.owner]?.takeIf { it.host == host } ?: AdminRow(host, problem = when {
            !host.canRead -> AdminProblem.Denied
            host.connection == null -> AdminProblem.Offline
            else -> null
          })
        }
        rows.value.forEach { if (it !== previous[it.host.owner]) load(it) }
      }
    }
  }

  fun exit() {
    observer?.cancel()
    observer = null
    requests.values.toList().forEach { it.cancel() }
    requests.clear()
    rows.value = emptyList()
  }

  fun refresh() = rows.value.forEach { if (!it.busy && it.setup == null) load(it) }

  private fun load(row: AdminRow) {
    if (row.host.canRead) run(row) { host, _ -> snapshot(host) }
  }

  private suspend fun snapshot(host: AdminHost): AdminRow {
    currentCoroutineContext().ensureActive()
    val connection = checkNotNull(host.connection)
    val json = connection.call("server.getConfig", "{}")
    val row = withContext(decode) { AdminCodec.config(host, json, page) }
    if (!host.canManage || page == AdminPage.Providers) return row
    return try {
      val agents = connection.call("tools.agentMcpServers", "{}")
      row.copy(agents = withContext(decode) { AdminCodec.agents(agents) })
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      row.copy(discoveryFailed = true)
    }
  }

  fun save(row: AdminRow, server: McpServer, original: McpServer? = null) {
    if (server.validation() != null || row.servers.find { it.name == server.name } !== original) return
    if (original != null && original.name != server.name) return
    mutate(row, "server.updateSettings", AdminCodec.save(server))
  }

  fun remove(row: AdminRow, server: McpServer) {
    if (row.servers.any { it === server }) mutate(row, "server.updateSettings", AdminCodec.remove(server.name))
  }

  fun setEnabled(row: AdminRow, provider: AdminProvider, enabled: Boolean) {
    if (row.owns(provider)) mutate(row, "server.updateSettings", AdminCodec.instance(provider, enabled))
  }

  fun remove(row: AdminRow, provider: AdminProvider) {
    if (row.owns(provider) && provider.configured) mutate(row, "server.updateSettings", AdminCodec.instance(provider, null))
  }

  fun update(row: AdminRow, provider: AdminProvider) {
    if (row.owns(provider) && provider.canUpdate && !provider.updating) {
      mutate(row, "server.updateProvider", AdminCodec.update(provider))
    }
  }

  private fun AdminRow.owns(provider: AdminProvider) = providers.any { it === provider }

  private fun mutate(row: AdminRow, method: String, payload: String) {
    if (!row.writable || row.setup != null) return
    run(row) { host, _ ->
      checkNotNull(host.connection).call(method, payload)
      snapshot(host)
    }
  }

  fun install(row: AdminRow, provider: AdminProvider) {
    if (row.owns(provider) && provider.canInstall && row.setup == null) {
      setup(row, provider, "install", "start", AdminCodec.target(provider.id))
    }
  }

  fun signIn(row: AdminRow, provider: AdminProvider) {
    if (row.owns(provider) && provider.canSignIn && row.setup == null) {
      setup(row, provider, "auth", "start", AdminCodec.signIn(provider.id))
    }
  }

  fun cancel(row: AdminRow) {
    val active = row.setup ?: return
    val provider = row.providers.firstOrNull { it.id == active.instanceId } ?: return
    when (active) {
      is Setup.Install -> if (active.operationId != null) setup(row, provider, "install", "cancel", AdminCodec.cancel(active))
      is Setup.Auth -> if (active.flowId != null) setup(row, provider, "auth", "cancel", AdminCodec.respond(active, false))
    }
  }

  fun complete(row: AdminRow, callback: String) {
    val auth = row.setup as? Setup.Auth ?: return
    val provider = row.providers.firstOrNull { it.id == auth.instanceId } ?: return
    if (auth.flowId != null && auth.callback != null && callback.trim().length in 1..16384) {
      setup(row, provider, "auth", "complete", AdminCodec.complete(auth, callback))
    }
  }

  fun accept(row: AdminRow, openBrowser: () -> Unit) {
    val auth = row.setup as? Setup.Auth ?: return
    val provider = row.providers.firstOrNull { it.id == auth.instanceId } ?: return
    if (auth.flowId != null && auth.consent != null) setup(row, provider, "auth", "respond", AdminCodec.respond(auth, true), openBrowser)
  }

  private fun setup(row: AdminRow, provider: AdminProvider, kind: String, action: String, payload: String, accepted: (() -> Unit)? = null) {
    if (!row.writable) return
    run(row) { host, publish ->
      val connection = checkNotNull(host.connection)
      fun parse(json: String) = if (kind == "install") AdminCodec.install(provider, json) else AdminCodec.auth(provider.id, json)
      var current = parse(connection.call("provider.$kind.$action", payload))
      currentCoroutineContext().ensureActive()
      if (current.active()) {
        accepted?.invoke()
        publish(row.copy(setup = current, problem = null))
        val first = current
        connection.subscribe("provider.$kind.subscribe", AdminCodec.target(provider.id)).first { json ->
          val next = parse(json)
          if (!first.matches(next)) throw AdminFailure(AdminProblem.Unconfirmed)
          current = next
          if (next.active()) publish(row.copy(setup = next, problem = null))
          !next.active()
        }
      }
      if (current.phase == "failed") throw AdminFailure(AdminProblem.Failed)
      snapshot(host)
    }
  }

  private fun run(row: AdminRow, action: suspend (AdminHost, (AdminRow) -> Unit) -> AdminRow) {
    if (row.host.connection == null || rows.value.none { it === row } || !scope.isActive) return
    val owner = row.host.owner
    requests.remove(owner)?.cancel()
    fun replace(next: AdminRow) {
      rows.value = rows.value.map { if (it.host.owner == owner) next else it }
    }
    replace(row.copy(busy = true, problem = null))
    val task = scope.launch(start = CoroutineStart.LAZY) {
      val request = coroutineContext.job
      fun publish(next: AdminRow) {
        if (request.isActive && requests[owner] === request) replace(next)
      }
      try {
        publish(action(row.host, ::publish))
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (error: Exception) {
        val problem = when (error) {
          is AdminFailure -> error.problem
          is WireFault, is IllegalArgumentException, is NoSuchElementException -> AdminProblem.Invalid
          else -> AdminProblem.Failed
        }
        publish(if (problem == AdminProblem.Denied) AdminRow(row.host, problem = problem)
          else row.copy(setup = null, problem = problem))
      } finally {
        if (requests[owner] === request) requests.remove(owner)
      }
    }
    requests[owner] = task
    task.start()
  }
}

private fun Setup.active() = phase !in listOf("succeeded", "failed", "cancelled", "idle")
private fun Setup.matches(next: Setup) = when (this) {
  is Setup.Auth -> next is Setup.Auth && (next.flowId == null || flowId == null || next.flowId == flowId)
  is Setup.Install -> next is Setup.Install && (next.operationId == null || operationId == null || next.operationId == operationId)
}
