package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isOlderSettledThread

/**
 * What one host puts into the thread list: its threads, the threads with an unsent message, and the user's changes it has not confirmed.
 * [countsUnsure] means its counts of older settled threads may be wrong until they are read again.
 */
internal class HostThreads(
  val presenter: ThreadListPresenter,
  val state: ShellState?,
  val unsent: Set<String>,
  patches: List<RowPatch>,
  private val live: Boolean,
  val countsUnsure: Boolean = false,
  private val asks: AskFollower = AskFollower(),
  val departed: Set<String> = emptySet(),
) {
  val env: EnvironmentId = presenter.environment

  val patches: Map<String, List<RowPatch>> =
    if (patches.isEmpty() || state == null) patches.groupBy { it.thread.value } else patches.filter { it.shownAt(state.cursor) }.groupBy { it.thread.value }

  val older: OlderSettled?
    get() = state?.olderSettled

  /** The sort key down to which this host's settled rows are complete, or null when no more can load now. */
  val frontier: String?
    get() = older?.takeIf { live && it.load !is LoadState.Failed }?.next?.let { ThreadListPresenter.settledKey(it.settledAt.epochMs, it.threadId?.value ?: AFTER_EVERY_ID) }

  /** The key of the topmost pinned thread that has one, with the user's own changes in. */
  fun firstPinKey(): String? {
    var first: String? = null
    fun take(thread: ThreadSummary?) {
      val key = thread?.takeIf { it.pinnedAt.isPresent && ThreadListPresenter.isListed(it) }?.pinOrderKey ?: return
      if (first.let { it == null || key < it }) first = key
    }
    state?.threads?.forEach { if (it.id.value !in patches) take(it) }
    for ((id, mine) in patches) take(mine.over(state?.threads?.get(id)))
    return first
  }

  fun childAsks(): ChildAsks = asks.at(state?.threads)

  fun row(id: String, held: ThreadSummary?, asks: ChildAsks, nowMs: Long): ThreadListRow? {
    val mine = patches[id]
    val listed = held?.takeIf(ThreadListPresenter::isListed)
    val summary = if (mine == null) listed else mine.over(listed)
    if (summary == null) return if (id in unsent) presenter.unsentOnly(ThreadId(id)) else null
    val project = state?.projects?.get(summary.projectId.value)?.title.orEmpty()
    val row = presenter.row(summary, project, listed != null && id in unsent, nowMs, asks.of(summary.id), asks.signals(env, summary.id))
    return if (mine != null && mine.any { it.marked && !it.accepted }) row.copy(pending = true) else row
  }

  /** The threads whose row may differ from [before], or null when any may. */
  fun changedSince(before: HostThreads): HashSet<String>? {
    val ids = HashSet<String>()
    ids += before.patches.keys
    ids += patches.keys
    if (unsent != before.unsent) {
      ids += before.unsent
      ids += unsent
    }
    if (state === before.state) return ids
    if (state == null || before.state == null || state.projects !== before.state.projects || older?.before != before.older?.before) return null
    val held = before.state.threads
    if (!state.threads.forEachPutSince(held) { ids += it }) {
      state.threads.forEach { if (held[it.id.value] !== it) ids += it.id.value }
      held.forEach { if (it.id.value !in state.threads) ids += it.id.value }
    }
    return ids.takeIf { it.size <= FOLLOWED_CHANGES }
  }

  private companion object {
    const val AFTER_EVERY_ID = "\uFFFF"
    const val FOLLOWED_CHANGES = 128
  }
}

/**
 * The thread list across every host, as of the last look. [next] takes a newer look and returns this
 * same instance when nothing moved. It holds only what it last saw, so a list nobody reads costs nothing.
 */
internal class Inbox private constructor(
  private val hosts: List<Seen>,
  private val sections: List<List<ThreadListRow>>,
  private val frontier: String?,
  val model: ThreadListModel,
) {
  private class Seen(
    val host: HostThreads,
    val asks: ChildAsks,
    val olderHeld: Map<String, Int>,
    val delegated: Map<String, ThreadReference>,
  ) {
    private val counts = host.older?.countsByProject.orEmpty()
    private val counted = counts.values.sum()
    val unloadedByProject = if (olderHeld.isEmpty()) counts else counts.mapValues { (project, total) -> (total - (olderHeld[project] ?: 0)).coerceAtLeast(0) }
    val unloaded: Int = maxOf(0, counted - olderHeld.values.sum())
    val frontier: String? = if (unloaded > 0 || (counted > 0 && host.countsUnsure)) host.frontier else null
  }

  /** When the next snooze ends, which changes its row with no word from the host. */
  val nextWakeAtMs: Long?
    get() = listOfNotNull(sections[SNOOZED].firstOrNull()?.snoozedUntilEpochMs, sections[UNSENT].mapNotNull { it.snoozedUntilEpochMs }.minOrNull()).minOrNull()?.takeUnless(::isIndefiniteSnooze)

  /** The hosts to read one more page from while the shelf lists fewer than [wanted] rows. */
  fun hostsToPage(wanted: Int): List<HostThreads> =
    if (frontier == null || model.section(ThreadListSection.Settled).size >= wanted) emptyList()
    else hosts.mapNotNull { seen -> seen.host.takeIf { seen.frontier == frontier && it.older?.load == LoadState.Idle } }

  fun next(current: List<HostThreads>, nowMs: Long): Inbox {
    val ended = { row: ThreadListRow -> row.snoozedUntilEpochMs.let { it != null && it <= nowMs } }
    val waking = sections[SNOOZED].takeWhile(ended) + sections[UNSENT].filter(ended)
    if (waking.isEmpty() && current.size == hosts.size && current.indices.all { current[it] === hosts[it].host }) return this
    val look = Look(nowMs)
    val seen = current.map { host ->
      val prior = hosts.firstOrNull { it.host.env == host.env }
      if (prior?.host === host) prior else prior?.let { look.changed(it, host) } ?: look.whole(host)
    }
    for (old in hosts) if (current.none { it.env == old.host.env }) look.replaced += old.host.env
    look.replaceWhole()
    for (row in waking) {
      val from = seen.firstOrNull { it.host.env == row.ref.environmentId } ?: continue
      val id = row.ref.threadId.value
      look.put(from.host.env, id, from.host.row(id, from.host.state?.threads?.get(id), from.asks, nowMs))
    }
    val frontier = seen.mapNotNull { it.frontier }.minOrNull()
    val settled = look.sections[SETTLED]
    val complete = if (frontier == null) settled.size else -settled.binarySearch { if (it.sortKey <= frontier) -1 else 1 } - 1
    val shelf = SettledShelf(
      settled.size + seen.sumOf { it.unloaded }, current.any { it.older?.load == LoadState.Loading }, current.any { it.older?.load is LoadState.Failed },
      if (seen.any { it.unloaded > 0 }) seen.associate { it.host.env to it.unloadedByProject } else emptyMap(),
      if (complete < settled.size) settled.subList(complete, settled.size) else emptyList(),
    )
    val departures = if (current.none { it.departed.isNotEmpty() }) emptyMap() else current.associate { it.env to it.departed }
    val delegates = buildSet {
      for (source in seen) for (id in source.delegated.keys) add(ThreadRef(source.host.env, ThreadId(id)))
    }
    val underParent = if (delegates.isEmpty()) emptyMap() else buildMap {
      for (source in seen) for ((id, parent) in source.delegated) {
        val env = parent.environmentId ?: source.host.env
        val host = current.firstOrNull { it.env == env } ?: continue
        val thread = host.state?.threads?.get(parent.threadId.value) ?: continue
        if (!thread.archivedAt.isPresent && !thread.deletedAt.isPresent) put(ThreadRef(source.host.env, ThreadId(id)), env)
      }
    }
    val unmoved = !look.moved && shelf == model.allShelf && complete == model.allSections[SETTLED].size &&
      departures == model.departures && underParent == model.underParent && delegates == model.delegates
    val shown = if (unmoved) model else ThreadListModel(
      Revisions.next(), look.sections.mapIndexed { at, rows -> if (at == SETTLED) rows.subList(0, complete) else rows },
      shelf, look.attention, departures, underParent, delegates,
    )
    return Inbox(seen, look.sections, frontier, shown)
  }

  private inner class Look(private val nowMs: Long) {
    val sections: MutableList<List<ThreadListRow>> = ArrayList(this@Inbox.sections)
    val replaced = HashSet<EnvironmentId>()
    var moved = false
      private set

    private var changedAttention: ArrayList<ThreadListRow>? = null
    val attention: List<ThreadListRow> get() = changedAttention ?: model.allAttention

    private fun updateAttention(old: ThreadListRow?, row: ThreadListRow?) {
      if ((old?.attention == null && row?.attention == null) || old == row) return
      val current = changedAttention ?: ArrayList(model.allAttention).also { changedAttention = it }
      if (old?.attention != null) current.removeAt(current.binarySearch(old, attentionOrder))
      if (row?.attention != null) current.add(-current.binarySearch(row, attentionOrder) - 1, row)
    }

    private val fresh = ArrayList<ThreadListRow>()
    private val own = arrayOfNulls<ArrayList<ThreadListRow>>(sections.size)

    fun whole(host: HostThreads): Seen {
      replaced += host.env
      val threads = host.state?.threads
      val older = host.older
      val asks = host.childAsks()
      val olderHeld = mutableMapOf<String, Int>()
      val delegated = mutableMapOf<String, ThreadReference>()
      threads?.forEach { thread ->
        thread.delegatedFrom?.let { delegated[thread.id.value] = it }
        if (older != null && isOlderSettledThread(thread, older.before)) olderHeld.adjust(thread, 1)
        host.row(thread.id.value, thread, asks, nowMs)?.let(fresh::add)
      }
      for (id in host.unsent + host.patches.keys) if (threads == null || id !in threads) host.row(id, null, asks, nowMs)?.let(fresh::add)
      return Seen(host, asks, olderHeld, delegated)
    }

    fun changed(prior: Seen, host: HostThreads): Seen? {
      val ids = host.changedSince(prior.host) ?: return null
      val before = prior.host.state?.threads
      val threads = host.state?.threads
      val asks = host.childAsks()
      ids += asks.movedSince(prior.asks)
      val cut = host.older?.before ?: Timestamp.None
      var olderHeld: MutableMap<String, Int>? = null
      var delegated: MutableMap<String, ThreadReference>? = null
      fun heldCounts() = olderHeld ?: prior.olderHeld.toMutableMap().also { olderHeld = it }
      for (id in ids) {
        val was = before?.get(id)
        val held = threads?.get(id)
        if (was?.delegatedFrom != held?.delegatedFrom) {
          val links = delegated ?: prior.delegated.toMutableMap().also { delegated = it }
          val parent = held?.delegatedFrom
          if (parent == null) links.remove(id) else links[id] = parent
        }
        if (was !== held && cut.isPresent) {
          if (was != null && isOlderSettledThread(was, cut)) heldCounts().adjust(was, -1)
          if (held != null && isOlderSettledThread(held, cut)) heldCounts().adjust(held, 1)
        }
        put(host.env, id, host.row(id, held, asks, nowMs))
      }
      return Seen(host, asks, olderHeld ?: prior.olderHeld, delegated ?: prior.delegated)
    }

    private fun MutableMap<String, Int>.adjust(thread: ThreadSummary, delta: Int) {
      val project = thread.projectId.value
      val count = (this[project] ?: 0) + delta
      if (count == 0) remove(project) else this[project] = count
    }

    fun put(env: EnvironmentId, id: String, row: ThreadListRow?) {
      if (row != null) {
        val rows = sections[row.section.ordinal]
        val index = rows.binarySearch(row, ORDER)
        if (index >= 0) {
          if (rows[index] != row) {
            updateAttention(rows[index], row)
            owned(row.section.ordinal)[index] = row
          }
          return
        }
      }
      var old: ThreadListRow? = null
      for (at in sections.indices) {
        val index = sections[at].indexOfFirst { it.ref.threadId.value == id && it.ref.environmentId == env }
        if (index < 0) continue
        old = owned(at).removeAt(index)
        break
      }
      updateAttention(old, row)
      if (row == null) return
      val rows = owned(row.section.ordinal)
      rows.add(-rows.binarySearch(row, ORDER) - 1, row)
    }

    fun replaceWhole() {
      if (replaced.isEmpty()) return
      val updated = attention.filterTo(ArrayList()) { it.ref.environmentId !in replaced }
      fresh.filterTo(updated) { it.attention != null }
      updated.sortWith(attentionOrder)
      changedAttention = updated
      val bySection = fresh.groupBy { it.section.ordinal }
      for (at in sections.indices) {
        val rows = sections[at].filterTo(ArrayList()) { it.ref.environmentId !in replaced }
        bySection[at]?.let(rows::addAll)
        rows.sortWith(ORDER)
        if (rows == sections[at]) continue
        own[at] = rows
        sections[at] = rows
        moved = true
      }
    }

    private fun owned(at: Int): ArrayList<ThreadListRow> =
      own[at] ?: ArrayList<ThreadListRow>(sections[at].size + 1).also {
        it.addAll(sections[at])
        own[at] = it
        sections[at] = it
        moved = true
      }
  }

  companion object {
    private val UNSENT = ThreadListSection.Unsent.ordinal
    private val SNOOZED = ThreadListSection.Snoozed.ordinal
    private val SETTLED = ThreadListSection.Settled.ordinal
    private val ORDER = compareBy<ThreadListRow>({ it.sortKey }, { it.ref.environmentId.value })
    private val NO_ROWS: List<List<ThreadListRow>> = List(ThreadListSection.entries.size) { emptyList() }

    fun empty(): Inbox = Inbox(emptyList(), NO_ROWS, null, ThreadListModel(Revisions.next(), NO_ROWS, SettledShelf(0, loading = false, failed = false)))
  }
}
