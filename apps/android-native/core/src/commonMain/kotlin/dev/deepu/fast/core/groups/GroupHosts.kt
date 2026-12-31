package dev.deepu.fast.core.groups

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.groupAccess(): (ThreadRef) -> GroupAccess {
  val registry = this as? Registry ?: return { GroupAccess.Offline }
  val owners = registry.engines.associate { it.owner.env to it.owner }
  return resolve@{ ref ->
    val owner = owners[ref.environmentId] ?: return@resolve GroupAccess.Offline
    val engine = registry.engines.firstOrNull { it.owner == owner } ?: return@resolve GroupAccess.Offline
    if (!engine.grantLease.isCurrent || !engine.permissions.allows("orchestration:operate") || !engine.mayRead(ref.threadId)) {
      return@resolve GroupAccess.ReadOnly
    }
    val session = registry.port(owner.env)?.sessions?.value ?: return@resolve GroupAccess.Offline
    val shell = engine.shell.value
    if (session.ended.isCompleted || !session.info.isCompleted || session.info.isCancelled ||
      shell.confirmedSession !== session.info.getCompleted().identity) return@resolve GroupAccess.Offline
    val thread = shell.state?.threads?.get(ref.threadId.value)
    if (thread == null || thread.archivedAt.isPresent || thread.deletedAt.isPresent) return@resolve GroupAccess.ReadOnly
    GroupAccess.Writable(session.commands)
  }
}
