package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun T3Core.handoff(scope: CoroutineScope, ref: ThreadRef) = HandoffController(scope, LiveHandoff(runtime as? Registry, ref))

suspend fun T3Core.scratchHandoffGzip(id: EnvironmentId): Boolean {
  val registry = runtime as? Registry ?: return false
  val session = registry.port(id)?.sessions?.value ?: return false
  val (origin, http) = registry.activeHttp(id, session) ?: return false
  return try {
    val reply = http.execute(HttpRequest("GET", "${origin.value}/.well-known/t3/environment", maxResponseBytes = 64 * 1024L))
    reply.code == 200 && withContext(Dispatchers.Default) {
      EnvironmentDescriptor.decodeJson(reply.body).supportsScratchGzip(id)
    }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    false
  }
}

internal fun EnvironmentDescriptor.supportsScratchGzip(id: EnvironmentId) =
  environmentId == id.value && capability("scratchHandoffGzip")

private class LiveHandoff(private val core: Registry?, override val ref: ThreadRef) : HandoffHost {
  private val source = ref.environmentId
  private val engine = core?.engines?.find { it.owner.env == source }
  private val port = core?.port(source)

  private fun valid(identity: SessionIdentity, requireDetail: Boolean) = engine != null && port != null && core?.port(source) === port &&
    engine.grantLease.isCurrent && engine.mayRead(ref.threadId) && engine.permissions.allows("orchestration:operate") &&
    engine.shell.value.confirmedSession === identity && (!requireDetail || engine.threadView(ref.threadId)?.value?.confirmedSession === identity)

  override suspend fun <P, R> call(rpc: Rpc<P, R>, input: P, allowed: () -> Boolean): Outcome<R> {
    val session = port?.sessions?.value ?: return Outcome.Offline
    val identity = session.info.await().identity
    fun current() = valid(identity, rpc !== HandoffCodec.adopt)
    if (!current()) return Outcome.NotPermitted
    val result = port.callOn(session, rpc, input) { current() && allowed() }
    return if (current()) result else Outcome.Unconfirmed
  }

  override suspend fun adopt(destination: ThreadRef): Outcome<Unit> {
    val host = if (destination == ref) this else LiveHandoff(core, destination)
    return host.call(HandoffCodec.adopt, destination.threadId) { true }
  }

  override fun requestId(): String? {
    val detail = engine?.threadView(ref.threadId)?.value?.state ?: return null
    var latest: TurnItem.HandoffRequest? = null
    detail.items.forEach { item ->
      if (item is TurnItem.HandoffRequest && item.header.runId != null && item.header.nodeId != null &&
        item.header.ordinal > (latest?.header?.ordinal ?: -1L)) latest = item
    }
    return latest?.header?.id?.value
  }

  override fun blocked(pendingRequest: Boolean): String? {
    val detail = engine?.threadView(ref.threadId)?.value?.state ?: return "Wait for the thread to reconnect."
    val row = engine.shell.value.state?.threads?.get(ref.threadId.value)
    return when {
      detail.meta.id != ref.threadId || detail.meta.deletedAt.isPresent -> "This thread is no longer available."
      detail.meta.archivedAt.isPresent || row?.archivedAt?.isPresent == true -> "Unarchive this thread before moving it."
      !pendingRequest && detail.runs.any { it.queueHeld } -> "Send or discard the held message before moving."
      !pendingRequest && (detail.runs.any { it.status.isActive } || row?.status?.isActive == true) ->
        "Wait for the turn to finish or stop it before moving this thread."
      engine.receipts.value.values.any {
        it.thread == ref.threadId && it.kind is OperationKind.Message &&
          it.status != ReceiptStatus.Accepted && it.status != ReceiptStatus.Echoed
      } -> "Send or discard the waiting message before moving."
      else -> null
    }
  }

  override fun targets(options: List<HandoffOption>): List<HandoffTarget> {
    val thread = engine?.threadView(ref.threadId)?.value?.state ?: return emptyList()
    val project = engine.shell.value.state?.projects?.get(thread.meta.projectId.value) ?: return emptyList()
    val checkout = project.checkout(source, core?.facts?.value?.get(source)?.scratchRoot)
    val paired = core?.environments?.value.orEmpty().associateBy { it.id }
    return options.mapNotNull { option ->
      val id = option.environmentId
      if (id == source) return@mapNotNull null
      val shell = if (paired[id]?.link == LinkStatus.Online) core?.shell(id)?.value else null
      val projects = buildList<Project> {
        if (shell?.confirmedSession != null) shell.state?.projects?.forEach { add(it) }
      }
      option.target(checkout, projects, core?.facts?.value?.get(id)?.scratchRoot)
    }
  }

  override fun available(target: HandoffTarget, folder: HandoffFolder): Boolean {
    if (folder.fromPeer) return true
    val shell = core?.shell(target.environmentId)?.value
    if (shell?.confirmedSession == null) return false
    val project = shell.state?.projects?.get(folder.id.value) ?: return false
    return !project.archivedAt.isPresent && project.workspaceRoot == folder.path
  }
}
