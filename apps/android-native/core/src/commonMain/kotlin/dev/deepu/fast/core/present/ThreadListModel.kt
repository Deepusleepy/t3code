package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.Timestamp

/** The thread list across every paired host, sorted by section and then by sort key. Two models are equal when they are the same revision. */
class ThreadListModel internal constructor(
  val revision: Long,
  internal val allSections: List<List<ThreadListRow>>,
  internal val allShelf: SettledShelf,
  internal val allAttention: List<ThreadListRow> = emptyList(),
  internal val departures: Map<EnvironmentId, Set<String>> = emptyMap(),
  internal val underParent: Map<ThreadRef, EnvironmentId> = emptyMap(),
  internal val delegates: Set<ThreadRef> = underParent.keys,
) {
  private val sections = if (delegates.isEmpty()) allSections else allSections.map { rows -> rows.filterNot { it.ref in delegates } }
  val attention = if (underParent.isEmpty()) allAttention else allAttention.filterNot { it.ref in underParent }
  val shelf = if (delegates.isEmpty()) allShelf else allShelf.visible(
    ThreadVisibility(hiddenCopies = delegates), sections[ThreadListSection.Settled.ordinal].size,
  )
  val waiting = attention.takeWhile { it.attention is Attention.Waiting }
  val badge = waiting.count { (it.attention as Attention.Waiting).signals.first().blocking }

  val rows: List<ThreadListRow> by lazy(LazyThreadSafetyMode.PUBLICATION) { sections.flatten() }

  val searchableRows: List<ThreadListRow>
    get() = if (shelf.beyondFrontier.isEmpty()) rows else rows + shelf.beyondFrontier

  fun section(section: ThreadListSection): List<ThreadListRow> = sections[section.ordinal]

  fun rowOf(ref: ThreadRef): ThreadListRow? = sections.firstNotNullOfOrNull { rows -> rows.firstOrNull { it.ref == ref } }

  fun rowOf(ref: ThreadRef, visibility: ThreadVisibility): ThreadListRow? {
    if (!visibility.includes(ref) || underParent[ref]?.let(visibility::includes) == true) return null
    return allSections.firstNotNullOfOrNull { rows -> rows.firstOrNull { it.ref == ref } }
  }

  fun visible(visibility: ThreadVisibility): ThreadListModel {
    if (visibility.unrestricted) return this
    val hidden = underParent.filterValues { visibility.includes(it) }.keys
    val visible = if (hidden.isEmpty()) visibility else visibility.copy(hiddenCopies = visibility.hiddenCopies + hidden)
    val kept = sections.map { rows -> rows.filter { visible.includes(it.ref) } }
    val settled = kept[ThreadListSection.Settled.ordinal]
    return ThreadListModel(
      Revisions.next(), kept, shelf.visible(visible, settled.size),
      allAttention.filter { visible.includes(it.ref) }, departures,
    )
  }

  override fun equals(other: Any?): Boolean = other is ThreadListModel && other.revision == revision

  override fun hashCode(): Int = revision.hashCode()
}

/** The Settled shelf as a whole. [total] counts the threads the hosts still hold back, beside the ones in the section. */
data class SettledShelf(
  val total: Int,
  val loading: Boolean,
  val failed: Boolean,
  private val unloaded: Map<EnvironmentId, Map<String, Int>> = emptyMap(),
  internal val beyondFrontier: List<ThreadListRow> = emptyList(),
) {
  internal fun visible(visibility: ThreadVisibility, loaded: Int): SettledShelf {
    val counts = unloaded.filterKeys(visibility::includes)
    val beyond = beyondFrontier.filter { visibility.includes(it.ref) }
    val pending = counts.values.sumOf { it.values.sum() }
    return SettledShelf(loaded + beyond.size + pending, loading && pending > 0, failed && pending > 0, counts, beyond)
  }

  fun remaining(host: EnvironmentId, project: ProjectId?): Int {
    val counts = unloaded[host].orEmpty()
    val missing = if (project == null) counts.values.sum() else counts[project.value] ?: 0
    return missing + beyondFrontier.count { it.ref.environmentId == host && (project == null || it.projectId == project) && it.attention !is Attention.Waiting }
  }
}

data class ThreadVisibility(
  val disabledEnvironmentIds: Set<String> = emptySet(),
  val hiddenCopies: Set<ThreadRef> = emptySet(),
) {
  internal val unrestricted get() = disabledEnvironmentIds.isEmpty() && hiddenCopies.isEmpty()

  fun includes(host: EnvironmentId) = host.value !in disabledEnvironmentIds

  fun includes(ref: ThreadRef) = includes(ref.environmentId) && ref !in hiddenCopies
}

data class ThreadMoves(
  private val departedTo: Map<ThreadRef, ThreadRef> = emptyMap(),
  private val removed: Set<ThreadRef> = emptySet(),
  private val observedFrom: Map<ThreadRef, ThreadRef> = emptyMap(),
  private val observedCreatedAt: Map<ThreadRef, Long> = emptyMap(),
  private val destinationProjects: Map<ThreadRef, ProjectRef> = emptyMap(),
  private val staleMoves: Set<Pair<ThreadRef, ThreadRef>> = emptySet(),
) {
  internal fun observe(list: ThreadListModel, previous: ThreadMoves?): ThreadMoves {
    val known = previous?.observedFrom.orEmpty()
    val prior = when {
      known.isEmpty() -> observedFrom
      observedFrom.isEmpty() || observedFrom === known -> known
      else -> known + observedFrom
    }
    var changes: MutableMap<ThreadRef, ThreadRef>? = null
    fun mutableLinks() = changes ?: prior.toMutableMap().also { changes = it }
    var stale = previous?.staleMoves.orEmpty()
    fun observe(source: ThreadRef, destination: ThreadRef) {
      if (source == destination || prior[destination] == source || (stale.isNotEmpty() && source to destination in stale)) return
      mutableLinks()[destination] = source
    }
    val rows = list.searchableRows
    for (row in rows) {
      row.departedTo?.let { observe(row.ref, it) }
      row.movedFrom?.let { observe(it, row.ref) }
    }
    val links = changes ?: prior
    if (links.isEmpty() && departedTo.isEmpty() && stale.isEmpty()) return this
    val projects = previous?.destinationProjects.orEmpty().toMutableMap()
    var departures = if (stale.isEmpty()) departedTo else departedTo.filterNot { (source, destination) -> source to destination in stale }
    val destinations = departedTo.values.toSet()
    val sources = links.values.toSet()
    val createdAt = previous?.observedCreatedAt.orEmpty().toMutableMap()
    for (row in rows) {
      if (!row.onHost) continue
      if (row.ref in links || row.ref in destinations) projects[row.ref] = ProjectRef(row.ref.environmentId, row.projectId)
      if (row.ref !in links && row.ref !in sources && row.ref !in departedTo && row.ref !in destinations) continue
      val original = createdAt.getOrPut(row.ref) { row.createdAtEpochMs }
      if (original != row.createdAtEpochMs) {
        createdAt[row.ref] = row.createdAtEpochMs
        fun evict(source: ThreadRef, destination: ThreadRef): Boolean {
          if (destination != row.ref && source != row.ref) return false
          if (source == row.movedFrom || destination == row.departedTo) return false
          stale = stale + (source to destination)
          return true
        }
        mutableLinks().entries.removeAll { (destination, source) -> evict(source, destination) }
        departures = departures.filterNot { (source, destination) -> evict(source, destination) }
      }
    }
    return copy(departedTo = departures, observedFrom = changes ?: prior, observedCreatedAt = createdAt, destinationProjects = projects, staleMoves = stale)
  }

  internal fun visibility(list: ThreadListModel, options: HomeOptions, scope: () -> LogicalProjectScope?): ThreadVisibility {
    val hosts = ThreadVisibility(options.disabledEnvironmentIds)
    if (observedFrom.isEmpty() && departedTo.isEmpty()) return hosts
    val members = scope()?.members
    fun enabled(ref: ThreadRef) = hosts.includes(ref) && (options.environmentId == null || ref.environmentId == options.environmentId)
    val earlier = mutableMapOf<ThreadRef, MutableSet<ThreadRef>>()
    fun link(source: ThreadRef, destination: ThreadRef) {
      if (source == destination || !enabled(source) || !enabled(destination)) return
      if (members != null && destinationProjects[destination] !in members) return
      earlier.getOrPut(destination) { mutableSetOf() }.add(source)
    }
    for ((destination, source) in observedFrom) link(source, destination)
    for ((source, destination) in departedTo) link(source, destination)
    if (earlier.isEmpty()) return hosts
    val present = mutableSetOf<ThreadRef>()
    val replaced = mutableSetOf<ThreadRef>()
    for (row in list.searchableRows) {
      if (!row.onHost) continue
      if (row.ref in earlier) present.add(row.ref)
      val original = observedCreatedAt[row.ref] ?: continue
      if (original != row.createdAtEpochMs) replaced.add(row.ref)
    }
    val roots = earlier.keys.filter { it in present || it in removed || it.threadId.value in list.departures[it.environmentId].orEmpty() }
    val hidden = mutableSetOf<ThreadRef>()
    val visited = mutableSetOf<ThreadRef>()
    val path = mutableSetOf<ThreadRef>()
    val stack = ArrayDeque<Pair<ThreadRef, Iterator<ThreadRef>>>()
    fun visit(ref: ThreadRef) {
      val sources = earlier[ref] ?: return
      if (!visited.add(ref)) return
      path.add(ref)
      stack.addLast(ref to sources.iterator())
    }
    val order = compareBy<ThreadRef>({ it !in present }, { it.environmentId.value }, { it.threadId.value })
    for (root in roots.sortedWith(order)) {
      visit(root)
      while (stack.isNotEmpty()) {
        val (ref, sources) = stack.last()
        if (!sources.hasNext()) {
          path.remove(ref)
          stack.removeLast()
          continue
        }
        val source = sources.next()
        if (source in path || source in replaced) continue
        hidden.add(source)
        visit(source)
      }
    }
    return ThreadVisibility(options.disabledEnvironmentIds, hidden)
  }
}

enum class ThreadListSection { Unsent, Pinned, Active, Working, Snoozed, Settled }

enum class RowStatus {
  Connecting,
  Approval,
  Input,
  NeedsYou,
  Request,
  Preparing,
  Working,
  Waiting,
  Failed,
  Limited,
  Done,
  Woke,
  Idle,
}

/**
 * [title] is null for a thread the list knows only by its unsent messages. [pending] is true while
 * a thread action on this row has not been accepted by the host yet; the row already shows its result.
 */
data class ThreadListRow(
  val ref: ThreadRef,
  val section: ThreadListSection,
  val sortKey: String,
  val title: String?,
  val projectId: ProjectId,
  val projectTitle: String,
  val environmentLabel: String?,
  val providerInstanceId: String?,
  val providerLabel: String?,
  val status: RowStatus,
  val statusSinceEpochMs: Long?,
  val updatedAtEpochMs: Long,
  val settledAtEpochMs: Long?,
  val snoozedUntilEpochMs: Long?,
  val pinned: Boolean,
  val unread: Boolean,
  val errorText: String?,
  val groupName: String?,
  val previewText: String?,
  val pending: Boolean = false,
  /** False while the thread is known only from an unsent message: the host has no thread to act on yet. */
  val onHost: Boolean = true,
  val attention: Attention? = null,
  val movedFrom: ThreadRef? = null,
  val departedTo: ThreadRef? = null,
  val createdAtEpochMs: Long = 0,
  val humanSendAtEpochMs: Long? = null,
  val completedAtEpochMs: Long? = null,
  val activeOrderKey: String? = null,
  val pinOrderKey: String? = null,
  val workingSendAtEpochMs: Long = createdAtEpochMs,
  val returnedAtEpochMs: Long = createdAtEpochMs,
  val failed: Boolean = false,
  val branch: String? = null,
  val worktreePath: String? = null,
  val pullRequests: String? = null,
  val issues: String? = null,
  val runningSubagentCount: Int = 0,
) {
  val pullSummary = pullRequests?.let { linkedSummary(it, pulls = true) }
  val issueSummary = issues?.let { linkedSummary(it, pulls = false) }

  /** Snoozed until woken by hand: no time wakes it. */
  val snoozedIndefinitely: Boolean
    get() = snoozedUntilEpochMs?.let(::isIndefiniteSnooze) == true
}

/** The host's snooze with no wake time: 9999-12-31T23:59:59.000Z or later. */
fun isIndefiniteSnooze(untilEpochMs: Long): Boolean = untilEpochMs >= INDEFINITE_SNOOZE_MS

const val INDEFINITE_SNOOZE_MS = 253_402_300_799_000L

data class WaitingSignal(
  val owner: ThreadRef,
  val request: PendingRequest?,
  val at: Timestamp,
  val childTitle: String? = null,
  val guestCount: Int = 0,
  val taskId: String? = null,
) {
  val blocking: Boolean get() = request?.blocking != false
  val cardId get() = request?.takeUnless {
    it.kind == RequestKind.Unknown || it.kind == RequestKind.DynamicToolCall || it.kind == RequestKind.UserInput && it.userOnly
  }?.id
}

sealed interface Attention {
  data class Waiting(val signals: List<WaitingSignal>) : Attention
  data class Result(val run: RunId?, val at: Timestamp, val failed: Boolean) : Attention
}

internal val signalOrder = compareBy<WaitingSignal>({ !it.blocking }, { it.at }, { it.owner.threadId.value }, { it.request?.id?.value }, { it.taskId })

internal val attentionOrder = compareBy<ThreadListRow>(
  {
    when (val attention = it.attention) {
      is Attention.Waiting -> if (attention.signals.first().blocking) 0 else 1
      is Attention.Result -> if (attention.failed) 2 else 3
      null -> 4
    }
  },
  {
    when (val attention = it.attention) {
      is Attention.Waiting -> attention.signals.first().at.epochMs
      is Attention.Result -> -attention.at.epochMs
      null -> 0L
    }
  },
  { it.ref.environmentId.value },
  { it.ref.threadId.value },
)
