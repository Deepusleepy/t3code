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
internal fun T3Core.adminHosts(): Flow<List<AdminHost>> {
  val registry = runtime as Registry
  val hosts = environments.flatMapLatest { environments ->
    val engines = registry.engines.associateBy { it.owner.env }
    val sources = environments.mapNotNull { env ->
      val engine = engines[env.id] ?: return@mapNotNull null
      val port = registry.port(env.id) ?: return@mapNotNull null
      port.sessions.map { session ->
        val connected = session != null && !session.ended.isCompleted && env.link == LinkStatus.Online
        AdminHost(engine.owner, env.label,
          if (connected) LiveAdmin(engine, port, checkNotNull(session)) else null,
          engine.permissions.allows("providers:manage"),
          engine.grantLease.isCurrent && engine.permissions.allows("orchestration:read"),
          canOperate = engine.permissions.allows("orchestration:operate"),
          canWriteSettings = engine.permissions.allows("settings:write"),
          canReadPeers = engine.permissions.allows("access:read"),
          canWritePeers = engine.permissions.allows("access:write"),
          canGrantFullAccess = engine.permissions.allows("source-control:write") && engine.permissions.allows("settings:write"))
      }
    }
    if (sources.isEmpty()) flowOf(emptyList()) else combine(sources) { it.toList() }
  }
  return hosts.distinctUntilChanged()
}

fun T3Core.adminStore(scope: CoroutineScope) = AdminStore(scope, adminHosts())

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

private data class LiveAdmin(
  val engine: EnvironmentEngine,
  val port: HostPort,
  val session: SessionPort,
) : AdminConnection {
  private fun allowed(method: String) = engine.grantLease.isCurrent && port.sessions.value === session &&
    !session.ended.isCompleted && engine.permissions.allows("orchestration:read") &&
    when (method) {
      "server.getConfig" -> true
      "peerLinks.list" -> engine.permissions.allows("access:read")
      "peerLinks.link", "peerLinks.pairClient", "peerLinks.pairLink", "peerLinks.answerRequest" ->
        engine.permissions.allows("access:write") && engine.permissions.allows("orchestration:operate")
      else -> engine.permissions.allows("providers:manage") && engine.permissions.allows("orchestration:operate")
    }

  override suspend fun call(method: String, payload: String): String {
    val rpc = Rpc<String, String>(method, { json, out -> out.append(json) }) { it.readRaw() }
    return when (val result = port.callOn(session, rpc, payload) { allowed(method) }) {
      is Outcome.Ok -> if (allowed(method)) result.value else throw AdminFailure(AdminProblem.Denied)
      Outcome.NotPermitted -> throw AdminFailure(AdminProblem.Denied)
      Outcome.Offline -> throw AdminFailure(AdminProblem.Offline)
      Outcome.Unconfirmed -> throw AdminFailure(AdminProblem.Unconfirmed)
      is Outcome.Unreadable -> throw AdminFailure(AdminProblem.Invalid)
      is Outcome.Refused -> throw AdminFailure(AdminProblem.Failed)
    }
  }

  override fun subscribe(method: String, payload: String) = flow {
    if (!allowed(method)) throw AdminFailure(AdminProblem.Denied)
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
        if (!allowed(method)) throw AdminFailure(AdminProblem.Denied)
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
