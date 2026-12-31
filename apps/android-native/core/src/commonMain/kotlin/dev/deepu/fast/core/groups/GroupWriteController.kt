package dev.deepu.fast.core.groups

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.DispatchOutcome
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface GroupAccess {
  data object Offline : GroupAccess
  data object ReadOnly : GroupAccess
  data object Disabled : GroupAccess
  class Writable(internal val commands: CommandPort) : GroupAccess
}

sealed interface GroupOutcome {
  data object Pending : GroupOutcome
  data object Succeeded : GroupOutcome
  data class Failed(val reason: String) : GroupOutcome
}

class GroupReport internal constructor(
  val generation: Long,
  internal val writes: List<GroupWrite>,
  val outcomes: Map<ThreadRef, GroupOutcome>,
) {
  val inFlight = outcomes.values.any { it == GroupOutcome.Pending }
  val failures = writes.mapNotNull { write ->
    val failed = outcomes[write.member.ref] as? GroupOutcome.Failed ?: return@mapNotNull null
    write.member to failed.reason
  }
  val byHost get() = outcomes.entries.groupBy { it.key.environmentId }
}

@OptIn(ExperimentalUuidApi::class)
class GroupWriteController(
  private val scope: CoroutineScope,
  private val newId: () -> String = { Uuid.random().toString() },
  private val access: (ThreadRef) -> GroupAccess?,
) {
  private val current = MutableStateFlow<GroupReport?>(null)
  val report = current.asStateFlow()

  fun create(name: String, members: List<GroupMember>): Boolean {
    val group = Group(newId(), requireNotNull(groupName(name)))
    return submit(members) { group }
  }

  fun join(member: GroupMember, group: Group) = submit(listOf(member)) { group }

  fun move(member: GroupMember, group: Group) = join(member, group)

  fun leave(member: GroupMember) = submit(listOf(member)) { null }

  fun rename(target: GroupTarget, name: String): Boolean {
    val next = requireNotNull(groupName(name))
    return submit(target.members) { requireNotNull(it.group).copy(name = next) }
  }

  fun dissolve(target: GroupTarget) = submit(target.members) { null }

  fun retryFailed(previous: GroupReport): Boolean {
    if (previous.inFlight || previous.failures.isEmpty()) return false
    return start(previous, previous.writes, previous.outcomes.filterValues { it == GroupOutcome.Succeeded })
  }

  private fun submit(members: List<GroupMember>, target: (GroupMember) -> Group?): Boolean {
    require(members.isNotEmpty() && members.distinctBy { it.ref }.size == members.size)
    val previous = current.value
    if (previous?.inFlight == true) return false
    return start(previous, members.map { GroupWrite(it, target(it), newId()) }, emptyMap())
  }

  private fun start(previous: GroupReport?, writes: List<GroupWrite>, done: Map<ThreadRef, GroupOutcome>): Boolean {
    val generation = (previous?.generation ?: 0) + 1
    val pending = GroupReport(generation, writes, writes.associate {
      it.member.ref to (done[it.member.ref] ?: GroupOutcome.Pending)
    })
    if (!current.compareAndSet(previous, pending)) return false
    val results = writes.map { write -> MutableStateFlow(write to (done[write.member.ref] ?: GroupOutcome.Pending)) }
    val job = scope.launch {
      coroutineScope {
        for (slot in results) {
          val (write, outcome) = slot.value
          if (outcome == GroupOutcome.Pending) launch { slot.value = dispatch(write) }
        }
      }
    }
    job.invokeOnCompletion {
      val completed = results.map { it.value }
      val outcomes = completed.associate { (write, outcome) ->
        write.member.ref to if (outcome == GroupOutcome.Pending) GroupOutcome.Failed("Update interrupted") else outcome
      }
      current.compareAndSet(pending, GroupReport(generation, completed.map { it.first }, outcomes))
    }
    return true
  }

  private suspend fun dispatch(write: GroupWrite): Pair<GroupWrite, GroupOutcome> {
    if (!write.member.membershipKnown) return write to GroupOutcome.Failed("Refresh this thread to check its group")
    val result = try {
      when (val host = access(write.member.ref)) {
        null, GroupAccess.Offline -> GroupOutcome.Failed("Host offline")
        GroupAccess.ReadOnly -> GroupOutcome.Failed("Read-only access")
        GroupAccess.Disabled -> GroupOutcome.Failed("Turn on thread groups in the host’s Labs settings")
        is GroupAccess.Writable -> when (val reply = host.commands.dispatch(write.encode()).await()) {
          is DispatchOutcome.Accepted -> GroupOutcome.Succeeded
          is DispatchOutcome.Refused -> return write.copy(commandId = newId()) to GroupOutcome.Failed(reply.reason.ifBlank { "Host refused the update" })
          is DispatchOutcome.Ambiguous -> GroupOutcome.Failed(reply.reason.ifBlank { "Could not confirm the update" })
          DispatchOutcome.NotSent -> GroupOutcome.Failed("Host offline")
          DispatchOutcome.SessionLost -> GroupOutcome.Failed("Connection lost")
          DispatchOutcome.NoReply -> GroupOutcome.Failed("No reply from host")
        }
      }
    } catch (error: Exception) {
      currentCoroutineContext().ensureActive()
      GroupOutcome.Failed(error.message?.takeIf { it.isNotBlank() } ?: "Could not update group")
    }
    return write to result
  }
}
