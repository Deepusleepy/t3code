package dev.deepu.fast.core.groups

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi

fun interface GroupHosts {
  operator fun invoke(ref: ThreadRef): GroupAccess?

  fun generations(target: GroupTarget): Map<String, Long> = target.members.associate { it.owner.env.value to it.owner.gen }

  fun latest(target: GroupTarget): List<GroupMember>? = target.members
}

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.groupAccess(): GroupHosts {
  val registry = runtime as? Registry ?: return GroupHosts { GroupAccess.Offline }
  val engines = registry.engines.associateBy { it.owner.env }
  return object : GroupHosts {
    override fun generations(target: GroupTarget) = registry.engines.associate { it.owner.env.value to it.owner.gen }

    private fun liveSession(id: EnvironmentId, shell: ShellView): SessionPort? {
      val session = registry.port(id)?.sessions?.value ?: return null
      if (session.ended.isCompleted || !session.info.isCompleted || session.info.isCancelled ||
        shell.confirmedSession !== session.info.getCompleted().identity) return null
      return session
    }

    override fun latest(target: GroupTarget): List<GroupMember>? {
      val shelf = registry.threads.value.shelf
      for (host in registry.environments.value) {
        val shell = registry.shell(host.id)?.value ?: return null
        if (host.link != LinkStatus.Online || shell.state == null || liveSession(host.id, shell) == null ||
          shelf.remaining(host.id, null) > 0) return null
      }
      if (target.members.any { engines[it.ref.environmentId]?.owner != it.owner || registry.shell(it.ref.environmentId) == null }) return null
      return registry.groupMembers().filter { it.group?.id == target.group.id }
    }

    override fun invoke(ref: ThreadRef): GroupAccess {
      val engine = engines[ref.environmentId] ?: return GroupAccess.Offline
      if (!engine.grantLease.isCurrent || registry.shell(ref.environmentId) !== engine.shell) return GroupAccess.Offline
      if (!engine.permissions.allows("orchestration:operate") || !engine.mayRead(ref.threadId)) return GroupAccess.ReadOnly
      val shell = engine.shell.value
      val session = liveSession(ref.environmentId, shell) ?: return GroupAccess.Offline
      val thread = shell.state?.threads?.get(ref.threadId.value)
      if (thread == null || thread.archivedAt.isPresent || thread.deletedAt.isPresent) return GroupAccess.ReadOnly
      return GroupAccess.Writable(engine.owner, session.commands)
    }
  }
}
