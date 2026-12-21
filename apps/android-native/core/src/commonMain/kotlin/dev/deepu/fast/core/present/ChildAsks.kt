package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp

/** What a hidden child thread asks of the user. [Approval] outranks [Input]. */
enum class ChildAsk { Input, Approval }

enum class ChildKind { Subagent, SideChat }

/** A subagent or side chat, at any depth below the open thread, that waits on the user. */
data class AskingChild(val ref: ThreadRef, val title: String, val kind: ChildKind, val ask: ChildAsk)

/** The thread a hidden child lives inside, as its own screen names it. */
data class ParentLink(val ref: ThreadRef, val title: String, val kind: ChildKind)

/**
 * Where a thread sits among its relatives: the thread it lives inside, and the children below it that wait on the user.
 * A subagent its provider runs by itself takes no messages ([takesMessages] is false).
 */
data class ThreadFamily(val parent: ParentLink?, val asking: List<AskingChild>, val takesMessages: Boolean = true) {
  companion object {
    val None = ThreadFamily(null, emptyList())
  }
}

internal class ChildAsks private constructor(private val threads: RecordMap<ThreadSummary>?, private val rolled: Map<String, Rolled>, private val anyAsks: Boolean) {
  private enum class Rolled { Input, UserOnlyInput, Approval }

  private val children: Map<String, List<ThreadSummary>> by lazy {
    val byParent = HashMap<String, ArrayList<ThreadSummary>>()
    threads?.forEach { thread ->
      val parent = thread.lineage.parent ?: return@forEach
      if (childKind(thread) != null && isPresent(thread)) byParent.getOrPut(parent.value, ::ArrayList).add(thread)
    }
    byParent
  }

  fun of(thread: ThreadId): ChildAsk? =
    when (rolled[thread.value]) {
      null -> null
      Rolled.Approval -> ChildAsk.Approval
      Rolled.Input, Rolled.UserOnlyInput -> ChildAsk.Input
    }

  fun family(environment: EnvironmentId, thread: ThreadId): ThreadFamily {
    val held = threads ?: return ThreadFamily.None
    val self = held[thread.value]
    val parentId = self?.lineage?.parent
    val parentKind = self?.let(::childKind)
    val parent =
      if (parentId == null || parentKind == null) null
      else held[parentId.value]?.let { ParentLink(ThreadRef(environment, parentId), titleOf(it), parentKind) }
    val takesMessages = parentKind != ChildKind.Subagent || !self.createdByProvider
    return ThreadFamily(parent, if (anyAsks) asking(environment, thread) else emptyList(), takesMessages)
  }

  private fun asking(environment: EnvironmentId, thread: ThreadId): List<AskingChild> {
    val seen = hashSetOf(thread.value)
    val pending = ArrayDeque<String>().apply { add(thread.value) }
    var out: ArrayList<AskingChild>? = null
    while (pending.isNotEmpty()) {
      for (child in children[pending.removeFirst()].orEmpty()) {
        if (!seen.add(child.id.value)) continue
        pending.add(child.id.value)
        if (!asksParent(child)) continue
        val ask = if (requestOf(child) == Rolled.Approval) ChildAsk.Approval else ChildAsk.Input
        (out ?: ArrayList<AskingChild>().also { out = it }).add(AskingChild(ThreadRef(environment, child.id), titleOf(child), childKind(child)!!, ask))
      }
    }
    return out ?: emptyList()
  }

  companion object {
    val Empty = ChildAsks(null, emptyMap(), false)

    fun of(threads: RecordMap<ThreadSummary>?): ChildAsks {
      if (threads == null) return Empty
      var any = false
      threads.forEach { if (!any && isPresent(it) && asksParent(it)) any = true }
      if (!any) return ChildAsks(threads, emptyMap(), false)
      val rolled = HashMap<String, Rolled>()
      fun raise(id: String, request: Rolled) {
        val held = rolled[id]
        if (held == null || request > held) rolled[id] = request
      }
      fun flag(first: ThreadId?, request: Rolled, seen: HashSet<String>) {
        var parentId = first
        while (parentId != null && seen.add(parentId.value)) {
          val parent = threads[parentId.value]
          if (request == Rolled.Input && (parent == null || isLive(parent))) return
          raise(parentId.value, request)
          parentId = if (parent != null && childKind(parent) != null) parent.lineage.parent else null
        }
      }
      threads.forEach { child ->
        if (!isPresent(child)) return@forEach
        val parentId = child.lineage.parent
        when (child.lineage.kind) {
          LineageKind.SideChat -> {
            val request = sideChatRequest(child)
            if (parentId != null && request != null) raise(parentId.value, request)
          }
          LineageKind.Subagent -> {
            val request = rolledUp(child, subagentRequest(child)) ?: return@forEach
            val parent = parentId?.let { threads[it.value] }
            val askedAt = child.pendingRequest?.createdAt
            if (request == Rolled.Input && parent != null && askedAt != null && askedAt.isPresent && wakeIsPending(parent, askedAt)) return@forEach
            flag(parentId, request, hashSetOf(child.id.value))
          }
          else -> Unit
        }
      }
      return ChildAsks(threads, rolled, true)
    }

    private fun isPresent(thread: ThreadSummary): Boolean = !thread.archivedAt.isPresent && !thread.deletedAt.isPresent

    private fun childKind(thread: ThreadSummary): ChildKind? =
      when (thread.lineage.kind) {
        LineageKind.Subagent -> ChildKind.Subagent
        LineageKind.SideChat -> ChildKind.SideChat
        else -> null
      }

    fun titleOf(thread: ThreadSummary): String =
      if (thread.lineage.kind == LineageKind.Subagent) FeedLabels.formatSubagentTitle(thread.title) else thread.title

    private fun isLive(thread: ThreadSummary): Boolean =
      thread.activityLive
        ?: (thread.status == RunStatus.Preparing || thread.status == RunStatus.Starting || thread.status == RunStatus.Running || thread.status == RunStatus.Waiting)

    private fun requestOf(thread: ThreadSummary): Rolled? =
      when (thread.pendingRequest?.kind) {
        null, RequestKind.AuthRefresh -> null
        RequestKind.UserInput -> Rolled.Input
        else -> Rolled.Approval
      }

    private fun subagentRequest(thread: ThreadSummary): Rolled? {
      if (thread.lineage.kind != LineageKind.Subagent || thread.createdByProvider) return null
      val asked = if (isLive(thread) || thread.pendingRequest?.userOnly == true) requestOf(thread) else null
      return asked ?: if (thread.backgroundTaskNeedsUser) Rolled.Input else null
    }

    private fun sideChatRequest(thread: ThreadSummary): Rolled? {
      if (thread.lineage.kind != LineageKind.SideChat) return null
      return requestOf(thread) ?: if (thread.backgroundTaskNeedsUser) Rolled.Input else null
    }

    private fun asksParent(thread: ThreadSummary): Boolean = subagentRequest(thread) != null || sideChatRequest(thread) != null

    private fun rolledUp(thread: ThreadSummary, request: Rolled?): Rolled? =
      if (request == Rolled.Input && (thread.pendingRequest?.userOnly == true || thread.backgroundTaskNeedsUser)) Rolled.UserOnlyInput else request

    private fun wakeIsPending(parent: ThreadSummary, askedAt: Timestamp): Boolean =
      parent.status == RunStatus.Queued ||
        !(atOrAfter(parent.latestRunRequestedAt, askedAt) ||
          ((parent.status == RunStatus.Interrupted || parent.status == RunStatus.Cancelled) && atOrAfter(parent.latestRunCompletedAt, askedAt)))

    private fun atOrAfter(at: Timestamp, since: Timestamp): Boolean = at.isPresent && at.epochMs >= since.epochMs
  }
}
