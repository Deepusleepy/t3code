package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.BackgroundTask
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a hidden child thread asks of the user. [Approval] outranks [Input]. */
enum class ChildAsk { Input, Approval }

enum class ChildKind { Subagent, SideChat }

/** A subagent or side chat, at any depth below the open thread, that waits on the user. */
data class AskingChild(val ref: ThreadRef, val title: String, val kind: ChildKind, val ask: ChildAsk, val request: PendingRequest? = null)

/** The thread a hidden child lives inside, as its own screen names it. */
data class ParentLink(val ref: ThreadRef, val title: String, val kind: ChildKind)

/**
 * Where a thread sits among its relatives: the thread it lives inside, and the children below it that wait on the user.
 * A subagent its provider runs by itself takes no messages ([takesMessages] is false). [leftRunning] is what goes on after its last turn.
 */
data class ThreadFamily(val parent: ParentLink?, val asking: List<AskingChild>, val takesMessages: Boolean = true, val leftRunning: List<BackgroundTask> = emptyList()) {
  companion object {
    val None = ThreadFamily(null, emptyList())
  }
}

/** What the hidden children of one thread list ask of the user. */
internal class ChildAsks
private constructor(private val threads: RecordMap<ThreadSummary>?, private val askers: List<Asker>, private val rolled: Map<String, List<Asker>>, private val askersBelow: Map<String, List<Asker>>) {
  private enum class Rolled(val ask: ChildAsk) { Input(ChildAsk.Input), UserOnlyInput(ChildAsk.Input), Approval(ChildAsk.Approval) }

  private data class Asker(val thread: ThreadSummary, val kind: ChildKind, val request: Rolled) {
    fun child(environment: EnvironmentId): AskingChild {
      val pending = thread.pendingRequest?.takeIf { it.kind != RequestKind.AuthRefresh && (kind == ChildKind.SideChat || isLive(thread) || it.userOnly) }
      return AskingChild(ThreadRef(environment, thread.id), titleOf(thread), kind, request.ask, pending)
    }
  }

  fun of(thread: ThreadId): ChildAsk? = rolled[thread.value]?.maxOfOrNull { it.request.ask }

  fun signals(environment: EnvironmentId, thread: ThreadId): List<WaitingSignal> =
    rolled[thread.value]?.map { asker ->
      val child = asker.child(environment)
      WaitingSignal(child.ref, child.request, child.request?.createdAt ?: asker.thread.backgroundTaskNeedsUserAt, child.title)
    }.orEmpty()

  /** What [thread] itself or any child below it waits on the user for. */
  fun within(thread: ThreadId): ChildAsk? {
    val own = threads?.get(thread.value)?.let(::requestOf)?.ask
    val below = askersBelow[thread.value]?.maxOfOrNull { it.request.ask }
    return if (own == null || (below != null && below > own)) below else own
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
    val asking = askersBelow[thread.value]?.map { it.child(environment) }
    return ThreadFamily(parent, asking.orEmpty(), takesMessages, self?.backgroundTasks.orEmpty())
  }

  /** The threads whose own ask differs from [before]. */
  fun movedSince(before: ChildAsks): List<String> =
    if (rolled === before.rolled) emptyList() else (rolled.keys + before.rolled.keys).filter { rolled[it] != before.rolled[it] }

  /** What [of] finds in [now], looking only at the threads that changed unless one of them began to ask. */
  fun following(now: RecordMap<ThreadSummary>?): ChildAsks {
    if (now === threads) return this
    if (now == null || threads == null) return of(now)
    var moved = false
    val added = ArrayList<Asker>()
    val followed =
      now.forEachPutSince(threads) { id ->
        val asked = askers.any { it.thread.id.value == id }
        if (!asked) now[id]?.let(::asker)?.let(added::add)
        if (asked || id in askersBelow) moved = true
      }
    return when {
      !followed -> of(now)
      moved || added.isNotEmpty() -> roll(now, askers.mapNotNull { now[it.thread.id.value]?.let(::asker) } + added)
      else -> ChildAsks(now, askers, rolled, askersBelow)
    }
  }

  companion object {
    val Empty = ChildAsks(null, emptyList(), emptyMap(), emptyMap())

    fun of(threads: RecordMap<ThreadSummary>?): ChildAsks {
      if (threads == null) return Empty
      var found: ArrayList<Asker>? = null
      threads.forEach { thread -> asker(thread)?.let { asker -> (found ?: ArrayList<Asker>().also { found = it }).add(asker) } }
      return roll(threads, found.orEmpty())
    }

    private fun roll(threads: RecordMap<ThreadSummary>, askers: List<Asker>): ChildAsks {
      if (askers.isEmpty()) return ChildAsks(threads, askers, emptyMap(), emptyMap())
      val rolled = HashMap<String, ArrayList<Asker>>()
      val below = HashMap<String, ArrayList<Asker>>()
      for (asker in askers) {
        climb(threads, asker.thread) { ancestor, _ -> below.getOrPut(ancestor, ::ArrayList).add(asker) }
        raise(threads, asker, rolled)
      }
      return ChildAsks(threads, askers, rolled, below)
    }

    private fun raise(threads: RecordMap<ThreadSummary>, asker: Asker, rolled: HashMap<String, ArrayList<Asker>>) {
      val child = asker.thread
      val request = asker.request
      fun flag(id: String) {
        rolled.getOrPut(id, ::ArrayList).add(asker)
      }
      if (asker.kind == ChildKind.SideChat) {
        child.lineage.parent?.let { flag(it.value) }
        return
      }
      val parent = child.lineage.parent?.let { threads[it.value] }
      val askedAt = child.pendingRequest?.createdAt
      if (request == Rolled.Input && parent != null && askedAt != null && askedAt.isPresent && wakeIsPending(parent, askedAt)) return
      climb(threads, child) { ancestor, held ->
        if (request == Rolled.Input && (held == null || isLive(held))) return
        flag(ancestor)
      }
    }

    private inline fun climb(threads: RecordMap<ThreadSummary>, from: ThreadSummary, visit: (ancestor: String, held: ThreadSummary?) -> Unit) {
      val seen = hashSetOf(from.id.value)
      var next = from.lineage.parent
      while (next != null && seen.add(next.value)) {
        val held = threads[next.value]
        visit(next.value, held)
        next = if (held != null && isPresent(held) && childKind(held) != null) held.lineage.parent else null
      }
    }

    private fun asker(thread: ThreadSummary): Asker? {
      val kind = childKind(thread) ?: return null
      if (!isPresent(thread) || ThreadListPresenter.isSettled(thread)) return null
      val request = (if (kind == ChildKind.Subagent) subagentRequest(thread) else sideChatRequest(thread)) ?: return null
      return Asker(thread, kind, request)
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
      if (thread.createdByProvider) return null
      val asked = if (isLive(thread) || thread.pendingRequest?.userOnly == true) requestOf(thread) else null
      val request = asked ?: if (thread.backgroundTaskNeedsUser) Rolled.Input else null
      return if (request == Rolled.Input && (thread.pendingRequest?.userOnly == true || thread.backgroundTaskNeedsUser)) Rolled.UserOnlyInput else request
    }

    private fun sideChatRequest(thread: ThreadSummary): Rolled? =
      requestOf(thread) ?: if (thread.backgroundTaskNeedsUser) Rolled.Input else null

    private fun wakeIsPending(parent: ThreadSummary, askedAt: Timestamp): Boolean =
      parent.status == RunStatus.Queued ||
        !(atOrAfter(parent.latestRunRequestedAt, askedAt) ||
          ((parent.status == RunStatus.Interrupted || parent.status == RunStatus.Cancelled) && atOrAfter(parent.latestRunCompletedAt, askedAt)))

    private fun atOrAfter(at: Timestamp, since: Timestamp): Boolean = at.isPresent && at.epochMs >= since.epochMs
  }
}

/** The [ChildAsks] of one host, worked out only when a reader asks. Safe from any thread. */
@OptIn(ExperimentalAtomicApi::class)
internal class AskFollower {
  private val last = AtomicReference(ChildAsks.Empty)

  fun at(threads: RecordMap<ThreadSummary>?): ChildAsks {
    val held = last.load()
    val now = held.following(threads)
    if (now !== held) last.store(now)
    return now
  }
}
