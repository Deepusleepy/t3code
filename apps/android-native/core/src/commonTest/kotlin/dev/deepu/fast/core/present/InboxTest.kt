package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.shellValues
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class InboxTest {
  private val seed: ShellState = shellValues("shell/two-projects-same-titles").fold(null as ShellState?) { state, value -> (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.state ?: state }!!
  private val plain: ThreadSummary = seed.threads["t3"]!!.copy(settledAt = Timestamp.None, settledOverride = null, pendingRequest = null)
  private val start = 1_797_325_200_000L

  private inner class Source(index: Int, private val random: Random) {
    private val presenter = ThreadListPresenter(EnvironmentId("env-$index"), "Host $index")
    private var state = seed.copy(olderSettled = OlderSettled(Timestamp(start - 40_000), Seq(0), mapOf("p" to 40), SettledCursor(Timestamp(start - 40_000), null), LoadState.Idle))
    private var unsent = emptySet<String>()
    private var patches = emptyList<RowPatch>()
    private var live = true
    private val asks = AskFollower()
    var threads = look(asks)
      private set

    fun look(asks: AskFollower = AskFollower()) = HostThreads(presenter, state, unsent, patches, live, asks = asks)

    private fun id() = "t${random.nextInt(60)}"

    private fun thread(id: String, now: Long): ThreadSummary {
      val at = Timestamp(now - random.nextLong(80_000))
      val live = random.nextBoolean()
      val blank = plain.copy(id = ThreadId(id), title = "Title ${random.nextInt(5)}", createdAt = at, updatedAt = at, status = if (live) RunStatus.Running else RunStatus.Completed, activityLive = live)
      return when (random.nextInt(10)) {
        0 -> blank.copy(pinnedAt = at)
        1 -> blank.copy(snoozedUntil = Timestamp(now + random.nextLong(20_000)), snoozedAt = at)
        2 -> blank.copy(archivedAt = at)
        in 3..5 -> child(blank, at)
        6 -> blank
        else -> blank.copy(settledAt = at, settledOverride = SettledOverride.Settled)
      }
    }

    private fun child(blank: ThreadSummary, at: Timestamp): ThreadSummary {
      val parent = ThreadId(id())
      val kind = if (random.nextInt(3) == 0) LineageKind.SideChat else LineageKind.Subagent
      val request = listOf(RequestKind.UserInput, RequestKind.Command, null)[random.nextInt(3)]?.let { PendingRequest(RuntimeRequestId("q"), it, at) }
      return blank.copy(lineage = Lineage(parent, parent, kind), pendingRequest = request, backgroundTaskNeedsUser = random.nextInt(6) == 0)
    }

    fun change(now: Long) {
      val older = state.olderSettled!!
      when (random.nextInt(14)) {
        0 -> state = state.copy(threads = state.threads.remove(id()))
        1 -> state = state.copy(projects = state.projects.put(plain.projectId.value, state.projects[plain.projectId.value]!!.copy(title = "Project ${random.nextInt(3)}")))
        2 -> unsent = List(random.nextInt(3)) { id() }.toSet()
        3 ->
          patches =
            List(random.nextInt(3)) {
              val id = id()
              val effect = listOf(RowEffect.Hide, RowEffect.Title("Renamed"), RowEffect.Show(thread(id, now)))[random.nextInt(3)]
              RowPatch(ThreadId(id), effect, if (random.nextBoolean()) Seq(state.cursor.value + 1) else null)
            }
        4 -> live = !live
        5 -> state = state.copy(olderSettled = older.copy(load = listOf(LoadState.Idle, LoadState.Loading, LoadState.Failed("no"))[random.nextInt(3)]))
        6 -> state = state.copy(olderSettled = older.copy(next = if (random.nextInt(4) == 0) null else SettledCursor(Timestamp(now - random.nextLong(80_000)), ThreadId(id()))))
        7 -> state = state.copy(olderSettled = older.copy(countsByProject = mapOf("p" to random.nextInt(60))))
        8 -> state = state.copy(olderSettled = older.copy(before = Timestamp(now - random.nextLong(80_000))))
        else -> repeat(1 + random.nextInt(4)) { id().let { state = state.copy(threads = state.threads.put(it, thread(it, now)), cursor = Seq(state.cursor.value + 1)) } }
      }
      threads = look(asks)
    }
  }

  @Test
  fun followingChangesShowsWhatAFreshLookShows() {
    var raised = 0
    for (seed in 1..8) {
      val random = Random(seed)
      val sources = List(3) { Source(it, random) }
      var inbox = Inbox.empty()
      var now = start
      repeat(300) { step ->
        now += random.nextLong(1_500)
        repeat(random.nextInt(3)) { sources.random(random).change(now) }
        val hosts = if (random.nextInt(20) == 0) sources.drop(1) else sources
        val looked = hosts.map { it.threads }
        inbox = inbox.next(looked, now)
        val fresh = Inbox.empty().next(hosts.map { it.look() }, now)
        val at = "seed $seed step $step"
        assertEquals(fresh.model.rows, inbox.model.rows, at)
        assertEquals(fresh.model.attention, inbox.model.attention, at)
        assertEquals(fresh.model.shelf, inbox.model.shelf, at)
        assertEquals(fresh.nextWakeAtMs, inbox.nextWakeAtMs, at)
        assertEquals(fresh.hostsToPage(100).map { it.env }, inbox.hostsToPage(100).map { it.env }, at)
        assertSame(inbox, inbox.next(looked, now), at)
        raised += inbox.model.rows.count { it.status == RowStatus.Approval || it.status == RowStatus.Input }
      }
    }
    assertTrue(raised > 1_000, "children asked on $raised rows")
  }
}
