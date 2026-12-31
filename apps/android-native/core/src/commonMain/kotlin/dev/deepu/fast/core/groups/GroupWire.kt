package dev.deepu.fast.core.groups

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonWriter

fun groupName(raw: String): String? {
  val clean = buildString {
    for (char in raw) append(if (char.isISOControl()) ' ' else char)
  }.trim().take(80)
  return clean.dropLastWhile { it.isHighSurrogate() }.trimEnd().ifEmpty { null }
}

data class Group(val id: String, val name: String) {
  init {
    require(id.length in 1..64 && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' })
    require(groupName(name) == name)
  }
}

data class GroupMember(
  val ref: ThreadRef,
  val title: String,
  val host: String,
  val group: Group?,
  val owner: Owner,
  val settled: Boolean = false,
  val membershipKnown: Boolean = true,
)

class GroupTarget(members: List<GroupMember>) {
  val members = members.toList()
  val group = requireNotNull(members.firstOrNull()?.group)
  val active = members.any { !it.settled }

  init {
    require(members.all { it.group?.id == group.id })
    require(members.distinctBy { it.ref }.size == members.size)
  }

  override fun equals(other: Any?) = this === other || other is GroupTarget && group == other.group && members == other.members

  override fun hashCode() = 31 * group.hashCode() + members.hashCode()
}

fun groupTargets(threads: List<GroupMember>) = threads.filter { it.group != null }
  .groupBy { it.group!!.id }.values.map(::GroupTarget).sortedBy { it.group.name.lowercase() }

fun T3Core.groupMembers(selected: ThreadRef? = null): List<GroupMember> = buildList {
  val engines = (this@groupMembers.runtime as? Registry)?.engines?.associateBy { it.owner.env } ?: return@buildList
  for (host in environments.value) {
    val engine = engines[host.id] ?: continue
    engine.shell.value.state?.threads?.forEach { thread ->
      if (thread.archivedAt.isPresent || thread.deletedAt.isPresent) return@forEach
      val ref = ThreadRef(host.id, thread.id)
      if (thread.group == null && ref != selected) return@forEach
      val group = thread.group?.let {
        if (it.id == null || it.name == null) null else try {
          Group(it.id, it.name)
        } catch (_: IllegalArgumentException) {
          null
        }
      }
      add(GroupMember(ref, thread.title, host.label, group, engine.owner, ThreadListPresenter.isSettled(thread),
        membershipKnown = thread.group == null || group != null))
    }
  }
}

internal data class GroupWrite(val member: GroupMember, val group: Group?, val commandId: String) {
  fun encode() = buildString {
    append("""{"type":"thread.group.set","commandId":""")
    JsonWriter.quote(this, commandId)
    append(""","threadId":""")
    JsonWriter.quote(this, member.ref.threadId.value)
    append(""","group":""")
    appendGroup(group)
    append(""","expectedGroup":""")
    appendGroup(member.group)
    append('}')
  }

  private fun StringBuilder.appendGroup(value: Group?) {
    if (value == null) {
      append("null")
      return
    }
    append("""{"id":""")
    JsonWriter.quote(this, value.id)
    append(""","name":""")
    JsonWriter.quote(this, value.name)
    append('}')
  }
}
