package dev.deepu.fast.core.admin

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class AdminStore(
  private val scope: CoroutineScope,
  private val hosts: Flow<List<AdminHost>>,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
) {
  private val rows = MutableStateFlow<List<AdminRow>>(emptyList())
  private var registry: dev.deepu.fast.core.runtime.Registry? = null

  internal fun seed(runtime: dev.deepu.fast.core.runtime.Registry) {
    registry = runtime
    rows.value = runtime.snapshots().mapNotNull { snapshot ->
      snapshot.admin.value[AdminPage.Both]?.copy(busy = true)
    }
  }
  val state = rows.asStateFlow()
  private val requests = mutableMapOf<Owner, Job>()
  private var observer: Job? = null
  private var page = AdminPage.Both
  private var token = 0L

  fun open(page: AdminPage = AdminPage.Both): Long {
    token++
    if (observer != null && this.page == page) return token
    exit()
    this.page = page
    rows.value = registry?.snapshots().orEmpty().mapNotNull { snapshot ->
      val saved = snapshot.admin.value
      (saved[page] ?: saved[AdminPage.Both])?.copy(busy = true)
    }
    var first = true
    observer = scope.launch {
      hosts.collect { current ->
        ensureActive()
        val previous = rows.value.associateBy { it.host.owner }
        for ((owner, row) in previous) {
          if (row.host !in current) requests.remove(owner)?.cancel()
        }
        rows.update { existing ->
          current.map { host ->
            existing.find { it.host == host } ?: AdminRow(host, problem = when {
              !host.canRead -> AdminProblem.Denied
              host.connection == null -> AdminProblem.Offline
              else -> null
            })
          }
        }
        rows.value.forEach { if (first || it !== previous[it.host.owner]) load(it) }
        first = false
      }
    }
    return token
  }

  fun exit(token: Long = this.token) {
    if (token != this.token) return
    observer?.cancel()
    observer = null
    requests.values.toList().forEach { it.cancel() }
    requests.clear()
    rows.update { emptyList() }
  }

  fun refresh() = rows.value.forEach {
    if (!it.busy && it.setup == null) load(it, follow = page == AdminPage.Providers && it.host.canManage)
  }

  private fun load(row: AdminRow, follow: Boolean = false) {
    if (row.host.canRead) run(row, follow = follow) { host, _ -> snapshot(host) }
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
    mutate(row, AdminCodec.save(server))
  }

  fun remove(row: AdminRow, server: McpServer) {
    if (row.servers.any { it === server }) mutate(row, AdminCodec.remove(server.name))
  }

  fun setEnabled(row: AdminRow, provider: AdminProvider, enabled: Boolean) {
    if (row.owns(provider)) mutate(row, AdminCodec.instance(provider, enabled))
  }

  fun remove(row: AdminRow, provider: AdminProvider) {
    if (row.owns(provider) && provider.configured) mutate(row, AdminCodec.instance(provider, null))
  }

  fun addClaudeAccount(row: AdminRow, name: String, folder: String) {
    val payload = row.createClaudeAccount(name, folder) ?: return
    mutate(row, payload)
  }

  fun switchClaudeAccount(row: AdminRow, provider: AdminProvider) {
    if (!row.owns(provider)) return
    val payload = row.switchClaudeDefault(provider) ?: return
    mutate(row, payload)
  }

  fun logoutClaudeAccount(row: AdminRow, provider: AdminProvider) {
    if (!row.writable || row.setup != null || !row.owns(provider) || !provider.supportsClaudeLogout) return
    run(row, follow = true) { host, _ ->
      val connection = checkNotNull(host.connection)
      val payload = obj("instanceId" to quote(provider.id), "fresh" to "true")
      val reply = connection.call("server.refreshProviders", payload)
      val refreshed = withContext(decode) { AdminCodec.refreshedProvider(provider.id, reply) }
      val current = snapshot(host)
      val account = current.claudeAccounts.singleOrNull { it.id == provider.id }
      if (!current.claude.allowed || refreshed?.matchesClaudeLogin(provider) != true ||
        account?.matchesClaudeLogin(provider) != true || account.instance != provider.instance) {
        return@run current.copy(problem = AdminProblem.Unconfirmed)
      }
      currentCoroutineContext().ensureActive()
      val result = connection.call("provider.auth.logout", AdminCodec.target(provider.id))
      val auth = AdminCodec.auth(provider.id, result)
      if (auth.phase != "idle") throw AdminFailure(AdminProblem.Failed)
      snapshot(host)
    }
  }

  fun update(row: AdminRow, provider: AdminProvider) {
    if (!row.writable || row.setup != null || !row.owns(provider) || !provider.canUpdate || provider.updating) return
    run(row, follow = true) { host, _ ->
      val json = checkNotNull(host.connection).call("server.updateProvider", AdminCodec.update(provider))
      val result = withContext(decode) { AdminCodec.updateResult(provider, json) }
      if (result == null) snapshot(host) else row.copy(updateResult = result, problem = null)
    }
  }

  private fun AdminRow.owns(provider: AdminProvider) = providers.any { it === provider }

  private fun mutate(row: AdminRow, payload: String) {
    if (!row.writable || row.setup != null) return
    run(row, follow = page != AdminPage.Servers) { host, _ ->
      checkNotNull(host.connection).call("server.updateSettings", payload)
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
    if (active is Setup.Auth) {
      if (rows.value.none { it === row }) return
      requests.remove(row.host.owner)?.cancel()
      val closed = row.copy(setup = null, busy = false)
      rows.update { all -> all.map { if (it === row) closed else it } }
      if (closed.writable && active.flowId != null) run(closed, markBusy = false) { host, _ ->
        checkNotNull(host.connection).call("provider.auth.cancel", AdminCodec.respond(active, false))
        snapshot(host)
      }
    } else if (active is Setup.Install && active.operationId != null) {
      val provider = row.providers.firstOrNull { it.id == active.instanceId } ?: return
      setup(row, provider, "install", "cancel", AdminCodec.cancel(active))
    }
  }

  fun submitCredentials(row: AdminRow, values: Map<String, String>) {
    val auth = row.setup as? Setup.Auth ?: return
    val provider = row.providers.firstOrNull { it.id == auth.instanceId } ?: return
    if (auth.flowId == null || auth.interactionId == null || values.size != auth.fields.size) return
    if (auth.fields.any { values[it.name].orEmpty().length !in 1..16384 }) return
    setup(row, provider, "auth", "respond", AdminCodec.credentials(auth, values))
  }

  fun complete(row: AdminRow, callback: String) {
    val auth = row.setup as? Setup.Auth ?: return
    val provider = row.providers.firstOrNull { it.id == auth.instanceId } ?: return
    if (auth.flowId != null && auth.acceptsCallback && auth.consent == null && callback.trim().length in 1..16384) {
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
    run(row, follow = true) { host, publish ->
      val connection = checkNotNull(host.connection)
      suspend fun parse(json: String) = withContext(decode) {
        if (kind == "install") AdminCodec.install(provider, json) else AdminCodec.auth(provider.id, json)
      }
      var current = parse(connection.call("provider.$kind.$action", payload))
      currentCoroutineContext().ensureActive()
      if (row.setup != null && !row.setup.matches(current)) throw AdminFailure(AdminProblem.Unconfirmed)
      if (current.active()) {
        if (current is Setup.Auth && current.flowId == null) return@run row.copy(setup = current)
        if (current is Setup.Install && current.operationId == null) throw AdminFailure(AdminProblem.Unconfirmed)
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

  private fun run(
    row: AdminRow,
    follow: Boolean = false,
    markBusy: Boolean = true,
    action: suspend (AdminHost, (AdminRow) -> Unit) -> AdminRow,
  ) {
    if (row.host.connection == null || rows.value.none { it === row } || !scope.isActive) return
    val owner = row.host.owner
    requests.remove(owner)?.cancel()
    fun replace(next: AdminRow) {
      rows.update { all -> all.map { if (it.host == row.host) next else it } }
    }
    if (markBusy) replace(row.copy(busy = true, problem = null))
    val task = scope.launch(start = CoroutineStart.LAZY) {
      val request = coroutineContext.job
      fun publish(next: AdminRow) {
        if (!request.isActive || requests[owner] !== request) return
        val cache = registry?.snapshots(owner)?.admin
        if (next.problem == AdminProblem.Denied) cache?.value = emptyMap()
        else if (next.setup == null && next.problem == null && !next.busy) {
          cache?.update { it + (page to next.copy(updateResult = null)) }
        }
        replace(if (next == row) row else next)
      }
      var latest = row
      try {
        latest = action(row.host, ::publish)
        publish(latest)
        if (follow && latest.setup == null) {
          row.host.connection.subscribe("subscribeServerConfig", AdminCodec.providerSubscription).collect { json ->
            val next = withContext(decode) { AdminCodec.providerEvent(latest, json) } ?: snapshot(row.host)
            if (next !== latest) {
              latest = next
              publish(next)
            }
          }
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (error: Exception) {
        val problem = when (error) {
          is AdminFailure -> error.problem
          is WireFault, is IllegalArgumentException, is NoSuchElementException -> AdminProblem.Invalid
          else -> AdminProblem.Failed
        }
        publish(if (problem == AdminProblem.Denied) AdminRow(row.host, problem = problem)
          else latest.copy(setup = null, problem = problem))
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
  is Setup.Auth -> next is Setup.Auth && flowId != null && next.flowId == flowId
  is Setup.Install -> next is Setup.Install && operationId != null && next.operationId == operationId
}
