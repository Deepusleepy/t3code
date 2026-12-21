package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isOlderSettledThread

/**
 * What one host puts into the thread list: its threads, the threads with an unsent message, and the user's changes it has not confirmed.
 * [strangersGone] counts removals of threads the list did not hold, which only the older-settled counts can show.
 */
internal class HostThreads(
  val presenter: ThreadListPresenter,
  val state: ShellState?,
  val unsent: Set<String>,
  patches: List<RowPatch>,
  private val live: Boolean,
  val strangersGone: Int = 0,
) {
  val env: EnvironmentId = presenter.environment

  val patches: Map<String, List<RowPatch>> =
    if (patches.isEmpty() || state == null) patches.groupBy { it.thread.value } else patches.filter { it.shownAt(state.cursor) }.groupBy { it.thread.value }

  val older: OlderSettled?
    get() = state?.olderSettled

  val changedSinceCounted: Boolean
    get() = older?.let { state!!.cursor > it.asOfSeq } == true

  /** The sort key down to which this host's settled rows are complete, or null when no more can load now. */
  val frontier: String?
    get() = older?.takeIf { live && it.load !is LoadState.Failed }?.next?.let { ThreadListPresenter.settledKey(it.settledAt.epochMs, it.threadId?.value ?: AFTER_EVERY_ID) }

  fun row(id: String, held: ThreadSummary?, asked: Set<String>?, nowMs: Long): ThreadListRow? {
    val mine = patches[id]
    val hidden = mine != null && mine.any { it.effect === RowEffect.Hide }
    val listed = held?.takeIf(ThreadListPresenter::isListed)
    val summary = if (hidden) null else listed ?: mine?.firstNotNullOfOrNull { (it.effect as? RowEffect.Show)?.summary }
    if (summary == null) return if (id in unsent) presenter.unsentOnly(ThreadId(id)) else null
    val project = state?.projects?.get(summary.projectId.value)?.title.orEmpty()
    val row = presenter.row(summary, project, listed != null && id in unsent, nowMs, asked != null && id in asked)
    if (mine == null) return row
    val title = mine.lastOrNull { it.effect is RowEffect.Title }?.let { (it.effect as RowEffect.Title).title } ?: row.title
    return row.copy(title = title, pending = mine.any { !it.accepted })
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
  /** The hosts whose older-settled counts this look found out of date. */
  val recounts: List<EnvironmentId>,
) {
  private class Seen(val host: HostThreads, val asked: Set<String>?, val olderHeld: Int)

  /** When the next snooze ends, which changes its row with no word from the host. */
  val nextWakeAtMs: Long?
    get() = listOfNotNull(sections[SNOOZED].firstOrNull()?.snoozedUntilEpochMs, sections[UNSENT].mapNotNull { it.snoozedUntilEpochMs }.minOrNull()).minOrNull()?.takeUnless(::isIndefiniteSnooze)

  /** The hosts to read one more page from while the shelf lists fewer than [wanted] rows. */
  fun hostsToPage(wanted: Int): List<HostThreads> =
    if (frontier == null || model.section(ThreadListSection.Settled).size >= wanted) emptyList()
    else hosts.mapNotNull { seen -> seen.host.takeIf { it.frontier == frontier && it.older?.load == LoadState.Idle } }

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
      look.put(from.host.env, id, from.host.row(id, from.host.state?.threads?.get(id), from.asked, nowMs))
    }
    val frontier = current.mapNotNull { it.frontier }.minOrNull()
    val settled = look.sections[SETTLED]
    val complete = if (frontier == null) settled.size else -settled.binarySearch { if (it.sortKey <= frontier) -1 else 1 } - 1
    val unloaded = seen.sumOf { maxOf(0, (it.host.older?.countsByProject?.values?.sum() ?: 0) - it.olderHeld) }
    val shelf = SettledShelf(settled.size + unloaded, current.any { it.older?.load == LoadState.Loading }, current.any { it.older?.load is LoadState.Failed })
    val unmoved = !look.moved && shelf == model.shelf && complete == model.section(ThreadListSection.Settled).size
    val shown = if (unmoved) model else ThreadListModel(Revisions.next(), look.sections.mapIndexed { at, rows -> if (at == SETTLED) rows.subList(0, complete) else rows }, shelf)
    return Inbox(seen, look.sections, frontier, shown, look.recounts)
  }

  private inner class Look(private val nowMs: Long) {
    val sections: MutableList<List<ThreadListRow>> = ArrayList(this@Inbox.sections)
    val replaced = HashSet<EnvironmentId>()
    val recounts = ArrayList<EnvironmentId>()
    var moved = false
      private set

    private val fresh = ArrayList<ThreadListRow>()
    private val own = arrayOfNulls<ArrayList<ThreadListRow>>(sections.size)

    fun whole(host: HostThreads): Seen {
      replaced += host.env
      val threads = host.state?.threads
      val older = host.older
      val asked = threads?.let(ThreadListPresenter::askedThroughChildren)
      var olderHeld = 0
      threads?.forEach { thread ->
        if (older != null && isOlderSettledThread(thread, older.before)) olderHeld++
        host.row(thread.id.value, thread, asked, nowMs)?.let(fresh::add)
      }
      for (id in host.unsent + host.patches.keys) if (threads == null || id !in threads) host.row(id, null, asked, nowMs)?.let(fresh::add)
      if (host.changedSinceCounted) recounts += host.env
      return Seen(host, asked, olderHeld)
    }

    fun changed(prior: Seen, host: HostThreads): Seen? {
      val ids = host.changedSince(prior.host) ?: return null
      val before = prior.host.state?.threads
      val threads = host.state?.threads
      var asked = prior.asked
      if (threads != null && (asked != null || ids.any { threads[it]?.lineage?.listed == false })) {
        asked = ThreadListPresenter.askedThroughChildren(threads)
        ids += prior.asked.orEmpty() - asked.orEmpty()
        ids += asked.orEmpty() - prior.asked.orEmpty()
      }
      val cut = host.older?.before ?: Timestamp.None
      var olderHeld = prior.olderHeld
      var recount = cut.isPresent && host.strangersGone != prior.host.strangersGone
      for (id in ids) {
        val was = before?.get(id)
        val held = threads?.get(id)
        if (was !== held && cut.isPresent) {
          if (was != null && isOlderSettledThread(was, cut)) olderHeld--
          if (held != null && isOlderSettledThread(held, cut)) olderHeld++
          recount = recount || countedDifferently(was, held, cut)
        }
        put(host.env, id, host.row(id, held, asked, nowMs))
      }
      if (recount && host.changedSinceCounted) recounts += host.env
      return Seen(host, asked, olderHeld)
    }

    fun put(env: EnvironmentId, id: String, row: ThreadListRow?) {
      if (row != null) {
        val rows = sections[row.section.ordinal]
        val index = rows.binarySearch(row, ORDER)
        if (index >= 0) {
          if (rows[index] != row) owned(row.section.ordinal)[index] = row
          return
        }
      }
      for (at in sections.indices) {
        val index = sections[at].indexOfFirst { it.ref.threadId.value == id && it.ref.environmentId == env }
        if (index < 0) continue
        owned(at).removeAt(index)
        break
      }
      if (row == null) return
      val rows = owned(row.section.ordinal)
      rows.add(-rows.binarySearch(row, ORDER) - 1, row)
    }

    fun replaceWhole() {
      if (replaced.isEmpty()) return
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

    fun empty(): Inbox = Inbox(emptyList(), NO_ROWS, null, ThreadListModel(Revisions.next(), NO_ROWS, SettledShelf(0, loading = false, failed = false)), emptyList())

    private fun countedDifferently(was: ThreadSummary?, held: ThreadSummary?, cut: Timestamp): Boolean {
      val before = was?.takeIf { mayCount(it, cut) }
      val after = held?.takeIf { mayCount(it, cut) }
      if (before == null || after == null) return before !== after
      return before.projectId != after.projectId || isOlderSettledThread(before, cut) != isOlderSettledThread(after, cut)
    }

    /** A thread settles after it is created, so one created past the cut never enters the count. */
    private fun mayCount(thread: ThreadSummary, cut: Timestamp): Boolean =
      thread.lineage.listed && (isOlderSettledThread(thread, cut) || thread.createdAt.epochMs < cut.epochMs)
  }
}
