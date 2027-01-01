package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.engine.*
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.runtimeMode
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.BranchQuery
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntime
import dev.deepu.fast.core.newthread.BRANCHES_SHOWN
import dev.deepu.fast.core.newthread.branches
import dev.deepu.fast.core.picker.*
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
  val facts: HostFacts? = null,
  val connection: ScheduleConnection? = null,
) {
  val projects = facts?.projects.orEmpty().associate { it.id to it.title }

  fun models(project: ProjectId?): List<ModelSelection> = facts?.providersIn(project).orEmpty()
    .filter { it.usable }.flatMap { provider -> provider.visibleModels().map { ModelSelection(provider.instanceId, it.slug) } }

  fun defaultModel(project: ProjectId?) = facts?.let {
    resolveModel(it.providersIn(project), null, it.projectDefaults[project], it.defaults, null)?.selection()
  }

  fun permissions(project: ProjectId?, model: ModelSelection?): TaskPermissions {
    if (facts == null) return TaskPermissions(listOf(RuntimeMode.ApprovalRequired), RuntimeMode.ApprovalRequired)
    val provider = facts.providersIn(project).firstOrNull { it.instanceId == model?.instanceId && it.usable }
      ?: return TaskPermissions(emptyList(), null)
    val modes = runtimeChoices(provider, facts.maxRuntime)
    val configured = facts.projectDefaults[project]?.runtimeMode ?: facts.defaults.runtimeMode
    val wanted = configured?.takeUnless { it == RuntimeMode.Unknown } ?: RuntimeMode.ApprovalRequired
    return TaskPermissions(modes, modes.lastOrNull { it <= wanted })
  }
}

data class TaskPermissions(val modes: List<RuntimeMode>, val default: RuntimeMode?)

private val wireModes = WireRuntime.entries.associateBy { runtimeMode(it) }
val RuntimeMode.taskWire get() = wireModes.getValue(this).wire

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

fun T3Core.schedules(scope: CoroutineScope) = SchedulesStore(scope, LiveSchedules(runtime as Registry, true))
fun T3Core.workflowRuns(scope: CoroutineScope) = WorkflowRunsStore(scope, LiveSchedules(runtime as Registry, false))

internal class RequestRefused(message: String) : Exception(message)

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
      hosts.map { host -> host.copy(facts = facts[host.owner.env]) }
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
      is Outcome.Refused -> throw RequestRefused(result.message ?: "Request refused")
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
