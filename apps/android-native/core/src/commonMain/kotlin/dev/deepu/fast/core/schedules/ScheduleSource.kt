package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.engine.*
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.BranchQuery
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.newthread.BRANCHES_SHOWN
import dev.deepu.fast.core.newthread.branches
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

data class ScheduleHost(
  val owner: Owner,
  val label: String,
  val online: Boolean,
  val canOperate: Boolean,
  val projects: Map<ProjectId, String> = emptyMap(),
  val models: List<ModelSelection> = emptyList(),
  val connection: ScheduleConnection? = null,
)

class ScheduleConnection internal constructor(internal val session: SessionPort) {
  override fun equals(other: Any?) = other is ScheduleConnection && other.session === session
  override fun hashCode() = session.hashCode()
}

interface ScheduleSource {
  suspend fun branches(host: ScheduleHost, project: ProjectId): List<String> = emptyList()
  val hosts: Flow<List<ScheduleHost>>
  fun subscribe(host: ScheduleHost, method: String, input: String): Flow<String>
  suspend fun request(host: ScheduleHost, method: String, input: String): String
  fun transcript(host: ScheduleHost, thread: ThreadId): Flow<List<String>>
}

fun T3Core.schedules(scope: CoroutineScope) = SchedulesStore(scope, LiveSchedules(this as Registry, true))
fun T3Core.workflowRuns(scope: CoroutineScope) = WorkflowRunsStore(scope, LiveSchedules(this as Registry, false))

internal class AccessDenied : Exception("Access denied")

@OptIn(ExperimentalCoroutinesApi::class)
private class LiveSchedules(private val core: Registry, tasks: Boolean) : ScheduleSource {
  private fun readable(engine: EnvironmentEngine) =
    engine.grantLease.isCurrent && engine.permissions.allows("orchestration:read")

  override val hosts = core.environments.flatMapLatest { environments ->
    val engines = core.engines.associateBy { it.owner.env }
    val links = environments.mapNotNull { env ->
      val engine = engines[env.id] ?: return@mapNotNull null
      if (env.link == LinkStatus.NeedsPairing) return@mapNotNull null
      engine.sessions.map { session ->
        if (!readable(engine)) null else ScheduleHost(
          engine.owner, env.label, env.link == LinkStatus.Online && session != null && !session.ended.isCompleted,
          engine.permissions.allows("orchestration:operate"), connection = session?.let(::ScheduleConnection),
        )
      }
    }
    if (links.isEmpty()) flowOf(emptyList()) else combine(links) { it.filterNotNull() }
  }.let { connections ->
    if (!tasks) connections else connections.combine(core.facts) { hosts, facts ->
      hosts.map { host ->
        val info = facts[host.owner.env] ?: return@map host
        host.copy(
          projects = info.projects.associate { it.id to it.title },
          models = info.providers.filter { it.usable }.flatMap { provider ->
            provider.models.map { ModelSelection(provider.instanceId, it.slug) }
          },
        )
      }
    }
  }.distinctUntilChanged()

  private fun current(host: ScheduleHost) = core.engines.firstOrNull {
    it.owner == host.owner && readable(it) && it.sessions.value === host.connection?.session
  }

  override suspend fun branches(host: ScheduleHost, project: ProjectId): List<String> {
    val session = current(host)?.sessions?.value ?: return emptyList()
    val root = core.facts.value[host.owner.env]?.projects?.find { it.id == project }?.workspaceRoot ?: return emptyList()
    val port = core.port(host.owner.env) ?: return emptyList()
    val result = port.callOn(session, PlainRpcs.listBranches, BranchQuery(cwd = root, limit = BRANCHES_SHOWN)) { current(host) != null }
    return if (result is Outcome.Ok && current(host) != null) result.value.branches().map { it.name } else emptyList()
  }

  override fun subscribe(host: ScheduleHost, method: String, input: String) = flow {
    val session = current(host)?.sessions?.value ?: error("Host disconnected")
    val chunks = Channel<String>(WireSession.MAX_ACK_WINDOW)
    val handle = session.subscribe(method, input, object : StreamSink {
      override fun chunk(text: String, start: Int, end: Int) {
        if (end - start > MAX_FRAME || !chunks.trySend(text.substring(start, end)).isSuccess) {
          chunks.close(WireFault("Schedule stream overflow"))
        }
      }

      override fun ended(end: StreamEnd) {
        chunks.close(if (end is StreamEnd.Refused && end.kind == RefusalKind.Forbidden) AccessDenied()
          else IllegalStateException("Subscription ended"))
      }
    })
    try {
      var first = true
      for (chunk in chunks) {
        if (current(host) == null) throw AccessDenied()
        val reader = JsonReader(chunk)
        reader.beginArray()
        while (reader.nextElement()) emit(reader.readRaw())
        reader.expectEnd()
        if (first) handle.caughtUp()
        first = false
        handle.ack()
      }
    } finally {
      chunks.cancel()
      handle.cancel()
    }
  }

  override suspend fun request(host: ScheduleHost, method: String, input: String): String {
    val port = core.port(host.owner.env) ?: error("Host disconnected")
    val session = current(host)?.sessions?.value ?: error("Host disconnected")
    fun permitted(): Boolean {
      val engine = current(host) ?: return false
      return method == "workflows.get" || engine.permissions.allows("orchestration:operate")
    }
    val rpc = Rpc<String, String>(method, { payload, out -> out.append(payload) }) {
      if (it.limit - it.pos > MAX_FRAME) it.fail("Response too large")
      it.readRaw()
    }
    return when (val result = port.callOn(session, rpc, input, ::permitted)) {
      is Outcome.Ok -> if (permitted()) result.value else throw AccessDenied()
      Outcome.NotPermitted -> throw AccessDenied()
      Outcome.Unconfirmed -> error("No confirmation. Refresh before retrying.")
      is Outcome.Refused -> error(result.message ?: "Request refused")
      else -> error("No response from host")
    }
  }

  override fun transcript(host: ScheduleHost, thread: ThreadId) = flow {
    val lease = current(host)?.open(thread) ?: error("Thread unavailable")
    try {
      lease.model.collect { model ->
        if (current(host) == null) throw AccessDenied()
        emit(model.rows.asReversed().asSequence().mapNotNull { row ->
          when (row) {
            is AssistantMessageRow -> row.text.slice((row.text.length - 4096).coerceAtLeast(0), row.text.length)
            is UserMessageRow -> "You · " + row.text.takeLast(4096)
            else -> null
          }
        }.take(32).toList().asReversed())
      }
    } finally {
      lease.release()
    }
  }.distinctUntilChanged()
}
