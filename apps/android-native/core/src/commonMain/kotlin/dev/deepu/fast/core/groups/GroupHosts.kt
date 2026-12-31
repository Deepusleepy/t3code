package dev.deepu.fast.core.groups

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi

fun interface GroupHosts {
  operator fun invoke(ref: ThreadRef): GroupAccess?

  fun latest(target: GroupTarget): List<GroupMember>? = target.members
}

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.groupAccess(): GroupHosts {
  val registry = this as? Registry ?: return GroupHosts { GroupAccess.Offline }
  val engines = registry.engines.associateBy { it.owner.env }
  return object : GroupHosts {
    override fun latest(target: GroupTarget): List<GroupMember>? {
      val shelf = registry.threads.value.shelf
      if (registry.environments.value.any { shelf.remaining(it.id, null) > 0 || registry.shell(it.id)?.value?.state == null }) return null
      if (target.members.any { engines[it.ref.environmentId]?.owner != it.owner || registry.shell(it.ref.environmentId) == null }) return null
      return registry.groupMembers().filter { it.group?.id == target.group.id }
    }

    override fun invoke(ref: ThreadRef): GroupAccess {
      val engine = engines[ref.environmentId] ?: return GroupAccess.Offline
      if (!engine.grantLease.isCurrent || registry.shell(ref.environmentId) !== engine.shell) return GroupAccess.Offline
      if (!engine.permissions.allows("orchestration:operate") || !engine.mayRead(ref.threadId)) return GroupAccess.ReadOnly
      val session = registry.port(ref.environmentId)?.sessions?.value ?: return GroupAccess.Offline
      val shell = engine.shell.value
      if (session.ended.isCompleted || !session.info.isCompleted || session.info.isCancelled ||
        shell.confirmedSession !== session.info.getCompleted().identity) return GroupAccess.Offline
      val thread = shell.state?.threads?.get(ref.threadId.value)
      if (thread == null || thread.archivedAt.isPresent || thread.deletedAt.isPresent) return GroupAccess.ReadOnly
      return GroupAccess.Writable(engine.owner, session.commands)
    }
  }
}
