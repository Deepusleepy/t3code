package dev.deepu.fast.core.projects

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.net.ReplyTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

data class AdminMachine(
  val owner: Owner,
  val label: String,
  val online: Boolean,
  val operate: Boolean,
  val settingsWrite: Boolean,
  val scratch: String? = null,
  val models: List<ModelSelection> = emptyList(),
)

interface ProjectAdminClient {
  val machines: Flow<List<AdminMachine>>
  fun cached(machine: AdminMachine): List<ProjectCheckout> = emptyList()
  suspend fun request(owner: Owner, method: String, payload: String): String
}

internal class AdminFailure(val reason: String) : Exception(reason)

private class LiveAdminClient(private val registry: Registry) : ProjectAdminClient {
  private fun engine(owner: Owner) = registry.engines.find {
    it.owner == owner && it.grantLease.isCurrent && it.permissions.allows("orchestration:read")
  }

  override val machines = combine(registry.environments, registry.facts) { hosts, facts ->
    hosts.mapNotNull { host ->
      if (host.link == LinkStatus.NeedsPairing) return@mapNotNull null
      val owner = registry.engines.find { it.owner.env == host.id }?.owner ?: return@mapNotNull null
      val grant = engine(owner)?.permissions ?: return@mapNotNull null
      val config = facts[host.id]
      AdminMachine(
        owner, host.label, host.link == LinkStatus.Online,
        grant.allows("orchestration:operate"), grant.allows("settings:write"),
        config?.takeIf { it.live && it.confirmedSession === registry.tools(host.id).identity }?.scratchRoot,
        config?.providers.orEmpty().filter { it.usable }.flatMap { provider ->
          provider.models.map { ModelSelection(provider.instanceId, it.slug) }
        },
      )
    }
  }.distinctUntilChanged()

  override fun cached(machine: AdminMachine) = buildList {
    engine(machine.owner)?.shell?.value?.state?.projects?.forEach {
      val project = it.checkout(machine.owner.env, machine.scratch)
      if (!project.isScratch) add(project)
    }
  }

  override suspend fun request(owner: Owner, method: String, payload: String): String {
    val port = registry.port(owner.env) ?: throw AdminFailure("Offline")
    val session = port.sessions.value ?: throw AdminFailure("Offline")
    val scope = when (method) {
      "projects.mutate" -> "orchestration:operate"
      "server.updateSettings", "sourceControl.signInStart", "sourceControl.signInWait", "sourceControl.signInCancel" -> "settings:write"
      else -> "orchestration:read"
    }
    fun valid() = engine(owner)?.permissions?.allows(scope) == true && port.sessions.value === session && !session.ended.isCompleted
    if (method == "sourceControl.signInWait") {
      val context = currentCoroutineContext()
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
    val rpc = Rpc<String, String>(method, { input, out -> out.append(input) }, JsonReader::readRaw)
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

fun T3Core.projectAdmin(scope: CoroutineScope) = ProjectAdminStore(scope, LiveAdminClient(runtime as Registry))
