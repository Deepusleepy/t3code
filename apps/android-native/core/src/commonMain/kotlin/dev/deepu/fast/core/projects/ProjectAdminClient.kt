package dev.deepu.fast.core.projects

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.admin.elements
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

data class AdminMachine(
  val owner: Owner,
  val label: String,
  val online: Boolean,
  val operate: Boolean,
  val settingsWrite: Boolean,
  val scratch: String? = null,
  val models: List<ModelSelection> = emptyList(),
  val sourceWrite: Boolean = false,
  val filesRead: Boolean = false,
  val homeDirectory: String? = null,
)

interface ProjectAdminClient {
  val machines: Flow<List<AdminMachine>>
  fun clones(owner: Owner): Flow<String> = emptyFlow()
  fun cached(machine: AdminMachine): List<ProjectCheckout> = emptyList()
  suspend fun request(owner: Owner, method: String, payload: String): String
}

internal class AdminFailure(val reason: String) : Exception(reason)

internal class LiveAdminClient(val registry: Registry) : ProjectAdminClient {
  private fun engine(owner: Owner) = registry.engines.find {
    it.owner == owner && it.grantLease.isCurrent && it.permissions.allows("orchestration:read")
  }

  override val machines = combine(registry.environments, registry.facts) { hosts, facts -> machines(hosts, facts) }.distinctUntilChanged()

  fun machines(
    hosts: List<dev.deepu.fast.core.runtime.EnvironmentModel> = registry.environments.value,
    facts: Map<dev.deepu.fast.core.EnvironmentId, dev.deepu.fast.core.facts.HostFacts> = registry.facts.value,
  ) = hosts.mapNotNull { host ->
      if (host.link == LinkStatus.NeedsPairing) return@mapNotNull null
      val owner = registry.engines.find { it.owner.env == host.id }?.owner ?: return@mapNotNull null
      val grant = engine(owner)?.permissions ?: return@mapNotNull null
      val config = facts[host.id]
      val live = config?.takeIf { it.live && it.confirmedSession === registry.tools(host.id).identity }
      AdminMachine(
        owner, host.label, host.link == LinkStatus.Online,
        grant.allows("orchestration:operate"), grant.allows("settings:write"),
        live?.scratchRoot,
        config?.providers.orEmpty().filter { it.usable }.flatMap { provider ->
          provider.models.map { ModelSelection(provider.instanceId, it.slug) }
        },
        grant.allows("source-control:write"), grant.allows("filesystem:read"),
        live?.homeDirectory?.takeIf { it.isNotBlank() } ?: live?.newProjectsRoot?.takeIf { it.isNotBlank() }
          ?: live?.scratchRoot?.takeIf { it.isNotBlank() } ?: live?.projects?.firstOrNull()?.workspaceRoot,
      )
    }

  override fun cached(machine: AdminMachine) = buildList {
    engine(machine.owner)?.shell?.value?.state?.projects?.forEach {
      val project = it.checkout(machine.owner.env, machine.scratch)
      if (!project.isScratch) add(project)
    }
  }

  override fun clones(owner: Owner) = flow {
    val port = registry.port(owner.env) ?: return@flow
    val session = port.sessions.value ?: return@flow
    if (engine(owner) == null) return@flow
    val chunks = Channel<String>(Channel.BUFFERED)
    val handle = session.subscribe("subscribeProjectClones", "{}", object : StreamSink {
      override fun chunk(text: String, start: Int, end: Int) {
        if (!chunks.trySend(text.substring(start, end)).isSuccess) chunks.close()
      }
      override fun ended(end: StreamEnd) { chunks.close() }
    })
    try {
      for (chunk in chunks) {
        if (engine(owner) == null || port.sessions.value !== session) return@flow
        chunk.elements().forEach { emit(it) }
        handle.caughtUp()
        handle.ack()
      }
    } finally {
      handle.cancel()
      chunks.cancel()
    }
  }

  override suspend fun request(owner: Owner, method: String, payload: String): String {
    val port = registry.port(owner.env) ?: throw AdminFailure("Offline")
    val session = port.sessions.value ?: throw AdminFailure("Offline")
    val scope = when (method) {
      "filesystem.browse" -> "filesystem:read"
      "projectClone.start" -> "source-control:write"
      "projects.createNew", "projects.mutate" -> "orchestration:operate"
      "server.updateSettings", "sourceControl.signInStart", "sourceControl.signInWait", "sourceControl.signInCancel" -> "settings:write"
      else -> "orchestration:read"
    }
    val context = currentCoroutineContext()
    fun valid() = context.isActive && engine(owner)?.permissions?.allows(scope) == true && port.sessions.value === session && !session.ended.isCompleted
    if (method == "sourceControl.signInWait") {
      while (valid()) {
        context.ensureActive()
        try {
          val result = session.guardedCall(method, payload, JsonReader::readRaw) { context.isActive && valid() }
          context.ensureActive()
          if (valid()) return result
        } catch (_: ReplyTimeout) {
          continue
        }
      }
      context.ensureActive()
      throw AdminFailure("Connection changed")
    }
    val rpc = Rpc<String, String>(method, { input, out -> out.append(input) }) { reader ->
      if (method == "filesystem.browse") reader.checkBrowseSize()
      reader.readRaw()
    }
    return when (val answer = port.callOn(session, rpc, payload, ::valid)) {
      is Outcome.Ok -> if (valid()) answer.value else throw AdminFailure("Connection changed")
      Outcome.Offline -> throw AdminFailure("Offline")
      Outcome.NotPermitted -> throw AdminFailure("Permission required")
      Outcome.Unconfirmed -> throw AdminFailure("Unconfirmed. Refresh to check.")
      is Outcome.Refused -> throw AdminFailure("Host declined the request")
      is Outcome.Unreadable -> throw AdminFailure("Unreadable reply")
    }
  }
}

fun T3Core.adminMachines(): Flow<List<AdminMachine>> = LiveAdminClient(runtime as Registry).machines

fun T3Core.projectAdmin(scope: CoroutineScope) = ProjectAdminStore(scope, LiveAdminClient(runtime as Registry))
