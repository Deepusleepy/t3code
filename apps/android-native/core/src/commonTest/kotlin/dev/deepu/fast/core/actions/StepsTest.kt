package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.shellValues
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StepsTest {
  private val shell: ShellState = shellValues("shell/two-projects-same-titles").fold(null as ShellState?) { state, value -> (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.state ?: state }!!
  private val start = 1_797_325_200_000L
  private val presenter = ThreadListPresenter(EnvironmentId("env"), "Host")
  private val fresh: ThreadSummary =
    shell.threads["t3"]!!.copy(
      settledAt = Timestamp.None, settledOverride = null, pendingRequest = null, status = RunStatus.Completed, latestRunId = RunId("run"),
      latestRunCompletedAt = Timestamp(start - 90_000), latestRunCompletedAtKnown = true, latestRunQuiet = false, lastVisitedAt = Timestamp(start - 80_000),
    )

  /** What a person can do to [row], and with [placed] also what another device's drag does. */
  private fun step(row: ThreadSummary, random: Random, at: Timestamp, placed: Boolean): Step =
    when (random.nextInt(if (placed) 9 else 8)) {
      0 -> Step.Settle()
      1 -> if (ThreadListPresenter.isSettled(row)) Step.Unsettle() else Step.Pin("gk")
      2 -> Step.Snooze(Timestamp(at.epochMs + 10_000_000 + random.nextLong(5_000_000)))
      3 -> Step.Wake
      4 -> Step.Pin(listOf(null, "gk", "0n").random(random))
      5 -> Step.Unpin
      6 -> if (canBeUnread(row)) Step.MarkUnread else Step.Wake
      7 -> Step.Archive
      else -> if (row.pinnedAt.isPresent || ThreadListPresenter.isSettled(row)) Step.Unpin else Step.Place(listOf("c", "tt").random(random))
    }

  private fun look(row: ThreadSummary, at: Timestamp) = presenter.rowOf(row, "p", at.epochMs).let { listOf(it.section, it.sortKey, it.pinned, it.unread, it.snoozedUntilEpochMs, row.archivedAt.isPresent) }

  @Test
  fun undoPutsAThreadBackWhereItStoodFromAnyStateItCanBeIn() {
    val random = Random(7)
    repeat(4_000) { round ->
      var now = start
      var before = fresh
      repeat(random.nextInt(5)) {
        now += 1_000
        val at = Timestamp(now)
        step(before, random, at, placed = true).takeIf { it != Step.Archive }?.let { before = it.on(before, at) }
      }
      val at = Timestamp(now + 1_000)
      val step = step(before, random, at, placed = false)
      val after = step.on(before, at)
      val undoneAt = Timestamp(now + 5_000)
      val back = stepsBack(before, after, undoneAt)
      val restored = back.on(after, undoneAt)
      val expected = if (back.any { it is Step.Snooze }) before.copy(snoozedAt = undoneAt) else before
      assertEquals(expected.snoozedAt, restored.snoozedAt, "round $round: $step, back by $back")
      assertEquals(look(expected, undoneAt), look(restored, undoneAt), "round $round: $step from $before, back by $back")
      assertEquals(Placement.of(before), Placement.of(restored), "round $round: $step, back by $back")
      assertEquals(restored.copy(updatedAt = undoneAt), back.on(restored, undoneAt).copy(updatedAt = undoneAt), "round $round: sending $back again changes nothing")
    }
  }

  @Test
  fun aNewKeySortsAboveTheFirstAsEveryClientMakesIt() {
    val made = listOf(null to "n", "n" to "h", "b" to "an", "bc" to "b", "ab" to "aan", "0n" to "0h", "0b" to "0an")
    for ((first, key) in made) assertEquals(key, keyAbove(first), "$first")
    for (corrupt in listOf("", "0", "na", "N", "n1")) assertNull(keyAbove(corrupt), corrupt)
  }

  @Test
  fun aKeptActionReadsBackAsItWasWritten() {
    val at = Timestamp(start)
    val steps = listOf(Step.Settle(at), Step.Settle(), Step.Unsettle(null), Step.Unsettle(Timestamp.None), Step.Snooze(at), Step.Wake, Step.Pin("n"), Step.Pin(null), Step.Unpin, Step.Place("c"), Step.MarkUnread, Step.Visit(at), Step.Archive, Step.Unarchive)
    val commands =
      listOf(ThreadCommand.Settle, ThreadCommand.Unsettle, ThreadCommand.Snooze(start), ThreadCommand.Wake, ThreadCommand.Pin, ThreadCommand.Unpin, ThreadCommand.MarkUnread, ThreadCommand.Archive, ThreadCommand.Unarchive, ThreadCommand.Undo(ThreadCommand.Snooze(start)), ThreadCommand.MarkSeen(dev.deepu.fast.core.present.Attention.Result(RunId("r"), at, true), bulk = true))
    for (command in commands) {
      val seen = Seen(at, "run", Pace.Queued, at, failed = true, request = "request", needsUser = true, needsUserAt = at, guestMessages = 2, childAsk = ChildAsk.entries.last())
      val none = Seen.of(fresh.copy(latestRunId = null, latestUserMessageAt = Timestamp.None), null)
      val expects = Expects.of(fresh, if (command is ThreadCommand.Undo) seen else none, steps, at).copy(stamp = Stamp(at, Timestamp.None, at, Timestamp.None, at).takeIf { command is ThreadCommand.Undo })
      val work = Work(steps, steps.indices.map { "id-$it" }, at, expects, ActionId("before"))
      val state = ActionState(ActionId("a"), ThreadRef(EnvironmentId("env"), ThreadId("t")), command, "Title", ActionPhase.Waiting, "id-0", effectsOf(work, fresh), work)
      val read = KeptActions.decode(KeptActions.encode(state))
      assertEquals(listOf(state.id, state.ref, state.command, state.title, state.work), listOf(read.id, read.ref, read.command, read.title, read.work))
    }
  }
}
