package dev.deepu.fast.core.admin

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.*
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

interface AdminConnection {
  suspend fun call(method: String, payload: String): String
  fun subscribe(method: String, payload: String): Flow<String>
}

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.adminHosts(): Flow<List<AdminHost>> {
  val registry = runtime as Registry
  val hosts = environments.flatMapLatest { environments ->
    val engines = registry.engines.associateBy { it.owner.env }
    val sources = environments.mapNotNull { env ->
      val engine = engines[env.id] ?: return@mapNotNull null
      val port = registry.port(env.id) ?: return@mapNotNull null
      port.sessions.map { session ->
        val connected = session != null && !session.ended.isCompleted && env.link == LinkStatus.Online
        adminHost(engine, port, session?.takeIf { connected }, env.label)
      }
    }
    if (sources.isEmpty()) flowOf(emptyList()) else combine(sources) { it.toList() }
  }
  return hosts.distinctUntilChanged()
}

internal fun adminHost(engine: EnvironmentEngine, port: HostPort, session: SessionPort?, label: String) =
  AdminHost(engine.owner, label,
    session?.let { LiveAdmin(engine, port, it) },
    engine.permissions.allows("providers:manage"),
    engine.grantLease.isCurrent && engine.permissions.allows("orchestration:read"),
    canOperate = engine.permissions.allows("orchestration:operate"),
    canWriteSettings = engine.permissions.allows("settings:write"),
    canReadPeers = engine.permissions.allows("access:read"),
    canWritePeers = engine.permissions.allows("access:write"),
    canGrantFullAccess = engine.permissions.allows("source-control:write") && engine.permissions.allows("settings:write"))

fun T3Core.adminStore(scope: CoroutineScope) = AdminStore(scope, adminHosts()).also { it.seed(runtime as Registry) }

internal fun T3Core.adminHost(environment: EnvironmentId) =
  adminHosts().map { hosts -> hosts.find { it.owner.env == environment } }.distinctUntilChanged()

internal fun AdminHost.liveThread(thread: ThreadId): Flow<ThreadState?> {
  val live = connection as? LiveAdmin ?: return flowOf(null)
  val views = live.engine.threadView(thread) ?: return flowOf(null)
  return views.map { view ->
    view.state?.takeIf {
      view.source == ViewSource.Live && view.freshness == Freshness.Current && !it.isDeleted &&
        it.meta.id == thread && view.confirmedSession === live.session.info.await().identity
    }
  }
}

internal fun adminScopes(method: String, payload: String): List<String> = when (method) {
  "server.getConfig", "server.refreshProviders", "subscribeServerConfig", "provider.install.subscribe" ->
    listOf("orchestration:read")
  "server.updateSettings" -> {
    val input = payload.fields("patch", "providerInstanceMutation")
    val patch = input.child("patch")
    buildList {
      if ("providerInstanceMutation" in input || "mcpServers" in patch) add("providers:manage")
      if (isEmpty() || patch.keys.any { it != "mcpServers" }) add("settings:write")
    }
  }
  "tools.agentMcpServers", "server.updateProvider", "provider.mcpSignIn.start", "provider.mcpSignIn.complete",
  "provider.auth.start", "provider.auth.complete", "provider.auth.respond", "provider.auth.cancel",
  "provider.auth.logout", "provider.auth.subscribe", "provider.install.start", "provider.install.cancel" ->
    listOf("providers:manage")
  "peerLinks.list" -> listOf("access:read")
  "peerLinks.link", "peerLinks.pairClient", "peerLinks.answerRequest" -> listOf("access:write")
  "peerLinks.pairLink" -> buildList {
    val access = payload.fields("access").required("access")
    add("access:write")
    add("orchestration:read")
    if (access != "read-only") add("orchestration:operate")
    if (access == "full-access") {
      add("settings:write")
      add("source-control:write")
    }
  }
  else -> throw AdminFailure(AdminProblem.Denied)
}

private data class LiveAdmin(
  val engine: EnvironmentEngine,
  val port: HostPort,
  val session: SessionPort,
) : AdminConnection {
  private fun allowed(scopes: List<String>) = engine.grantLease.isCurrent && port.sessions.value === session &&
    !session.ended.isCompleted && scopes.all(engine.permissions::allows)

  override suspend fun call(method: String, payload: String): String {
    val scopes = adminScopes(method, payload)
    val rpc = Rpc<String, String>(method, { json, out -> out.append(json) }) { it.readRaw() }
    return when (val result = port.callOn(session, rpc, payload) { allowed(scopes) }) {
      is Outcome.Ok -> if (allowed(scopes)) result.value else throw AdminFailure(AdminProblem.Denied)
      Outcome.NotPermitted -> throw AdminFailure(AdminProblem.Denied)
      Outcome.Offline -> throw AdminFailure(AdminProblem.Offline)
      Outcome.Unconfirmed -> throw AdminFailure(AdminProblem.Unconfirmed)
      is Outcome.Unreadable -> throw AdminFailure(AdminProblem.Invalid)
      is Outcome.Refused -> throw AdminFailure(AdminProblem.Failed)
    }
  }

  override fun subscribe(method: String, payload: String) = flow {
    val scopes = adminScopes(method, payload)
    if (!allowed(scopes)) throw AdminFailure(AdminProblem.Denied)
    val chunks = Channel<String>(Channel.BUFFERED)
    val handle = session.subscribe(method, payload, object : StreamSink {
      override fun chunk(text: String, start: Int, end: Int) {
        if (!chunks.trySend(text.substring(start, end)).isSuccess) chunks.close(AdminFailure(AdminProblem.Failed))
      }

      override fun ended(end: StreamEnd) {
        val problem = when {
          end is StreamEnd.Refused && end.kind == RefusalKind.Forbidden -> AdminProblem.Denied
          end == StreamEnd.Lost -> AdminProblem.Offline
          else -> AdminProblem.Failed
        }
        chunks.close(AdminFailure(problem))
      }
    })
    try {
      for (chunk in chunks) {
        if (!allowed(scopes)) throw AdminFailure(AdminProblem.Denied)
        withContext(Dispatchers.Default) { chunk.elements() }.forEach { emit(it) }
        handle.caughtUp()
        handle.ack()
      }
    } finally {
      handle.cancel()
      chunks.cancel()
    }
  }
}
