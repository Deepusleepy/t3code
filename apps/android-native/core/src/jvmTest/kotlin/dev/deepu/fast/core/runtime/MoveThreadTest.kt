package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** Pin, settle, snooze, mark unread and archive, against a host that keeps upstream's rules. */
@OptIn(ExperimentalCoroutinesApi::class)
class MoveThreadTest {
  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun CoreRig.row(ref: ThreadRef): ThreadListRow? = core.threads.value.rows.firstOrNull { it.ref == ref }

  private fun CoreRig.section(ref: ThreadRef): ThreadListSection? = row(ref)?.section

  private fun CoreRig.sent(): List<String?> = world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" }

  private fun CoreRig.offline() {
    host.refuseUpgrades = 503
    host.killAll()
    pass()
  }

  private fun CoreRig.online() {
    host.refuseUpgrades = null
    core.network(NetworkEvent.Available)
    pass(60_000)
  }

  private fun CoreRig.tomorrow() = ThreadCommand.Snooze(wallAheadMs + 24L * 3_600_000)

  private fun CoreRig.failure(): ActionPhase.Failed = assertIs<ActionPhase.Failed>(core.actions.value.actions.single().phase)

  private fun CoreRig.at(ref: ThreadRef) = row(ref)?.let { listOf(it.section, it.pinned, it.snoozedUntilEpochMs, it.unread, it.sortKey) }

  private fun CoreRig.commands() = listOf(ThreadCommand.Settle, tomorrow(), ThreadCommand.Pin, ThreadCommand.MarkUnread, ThreadCommand.Archive)

  @Test
  fun everyActionShowsAtTheTouchCostsOneRowAndIsUndone() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val before = rig.at(ref)
    val seen = ArrayList<ThreadListModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it } }
    for (command in rig.commands()) {
      val prior = rig.core.threads.value.rows.toSet()
      val id = assertNotNull(rig.core.perform(ref, command), "$command")
      rig.settle()
      val touched = rig.core.threads.value.rows.toSet()
      assertEquals(setOf(ref), ((prior - touched) + (touched - prior)).map { it.ref }.toSet(), "$command")
      val shown = rig.at(ref)
      assertTrue(shown != before, "$command")
      assertEquals(id, rig.core.actions.value.done?.id)
      rig.pass()
      assertTrue(rig.core.actions.value.actions.isEmpty(), "$command")
      assertEquals(shown?.take(4), rig.at(ref)?.take(4), "$command")
      assertNotNull(rig.core.undo(id), "$command")
      rig.settle()
      assertEquals(before, rig.at(ref), "undo of $command at the touch")
      assertNull(rig.core.actions.value.done)
      rig.pass()
      assertTrue(rig.core.actions.value.actions.isEmpty(), "undo of $command")
      assertEquals(before, rig.at(ref), "undo of $command on the host")
    }
    assertTrue(seen.none { list -> list.rows.any { it.pending } }, "a host that answers never dims a row")
    assertEquals(
      listOf("thread.settle", "thread.unsettle", "thread.snooze", "thread.unsnooze", "thread.pin", "thread.unpin", "thread.mark-unread", "thread.archive", "thread.unarchive"),
      rig.sent(),
    )
    rig.assertQuiet()
  }

  @Test
  fun undoPutsBackEverythingSettlingTookAway() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    rig.world.elsewhere(ref.threadId.value, "thread.active.reorder", "orderKey" to "gk")
    rig.world.elsewhere(ref.threadId.value, "thread.pin", "orderKey" to "mm")
    rig.pass()
    val before = rig.at(ref)
    assertEquals(ThreadListSection.Pinned, rig.section(ref))
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.pass()
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    rig.core.undo(id)
    rig.pass()
    assertEquals(before, rig.at(ref))
    rig.core.perform(ref, ThreadCommand.Unpin)
    rig.pass()
    assertTrue(rig.row(ref)!!.sortKey.startsWith("0gk"), "its place among the active threads came back too")
  }

  @Test
  fun aRefusalPutsTheRowBackInWordsAPersonCanUse() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val before = rig.at(ref)
    rig.host.faults.delay(3_000) { it.text.contains("thread.updated") }
    rig.world.ask(ref.threadId.value, listOf("request-1" to "Run it?"))
    assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.settle()
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    rig.pass(500)
    assertEquals(before, rig.at(ref))
    assertEquals(ActionPhase.Failed(ActionFailure.Refused, "This thread is waiting on an approval or question. Answer it before settling."), rig.failure())
    assertNull(rig.core.actions.value.done)
    assertEquals(emptyList(), rig.sent())
    rig.assertQuiet()
  }

  @Test
  fun whatTheHostWouldRefuseAnywayNeverMovesTheRow() = runTest {
    val rig = paired()
    val working = rig.ref(1)
    val asking = rig.ref(2)
    rig.world.ask(working.threadId.value, emptyList())
    rig.world.ask(asking.threadId.value, listOf("request-1" to "Run it?"))
    rig.pass()
    val cases = listOf(Triple(working, ThreadCommand.Settle, ActionFailure.Working), Triple(working, ThreadCommand.Archive, ActionFailure.Working), Triple(asking, ThreadCommand.Settle, ActionFailure.AsksYou), Triple(asking, rig.tomorrow(), ActionFailure.AsksYou), Triple(rig.ref(3), ThreadCommand.Snooze(rig.wallAheadMs - 1), ActionFailure.TimePassed))
    for ((ref, command, reason) in cases) {
      val before = rig.row(ref)
      val id = assertNotNull(rig.core.perform(ref, command))
      rig.pass()
      assertEquals(before, rig.row(ref))
      assertEquals(ActionPhase.Failed(reason, null), rig.core.actions.value.of(id)?.phase)
      assertNull(rig.core.actions.value.done)
      rig.core.dismissAction(id)
    }
    assertEquals(emptyList(), rig.sent())
    assertEquals(ActionFailure.Working, rig.core.choices(working)?.leadBlock)
    assertEquals(null to ActionFailure.AsksYou, rig.core.choices(working)?.snoozeBlock to rig.core.choices(asking)?.snoozeBlock)
  }

  @Test
  fun anActionMadeOfflineWaitsAnHourAndLandsOnce() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.offline()
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.settle()
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    rig.pass(3_000)
    assertEquals(ActionPhase.Waiting, rig.core.actions.value.of(id)?.phase)
    assertEquals(true, rig.row(ref)?.pending)
    rig.pass(3_600_000)
    assertEquals(ThreadListSection.Settled, rig.section(ref))
    rig.online()
    assertTrue(rig.core.actions.value.actions.isEmpty())
    assertEquals(ThreadListSection.Settled to false, rig.row(ref)?.let { it.section to it.pending })
    assertEquals(listOf("thread.settle"), rig.sent())
    rig.assertQuiet()
  }

  @Test
  fun aThreadThatMovedOnWhileThePhoneWasOfflineIsLeftAsItIs() = runTest {
    val rig = paired()
    val answered = rig.ref(1)
    val pinned = rig.ref(3)
    rig.offline()
    rig.core.perform(answered, ThreadCommand.Settle)
    rig.core.perform(pinned, ThreadCommand.Settle)
    rig.pass(3_000)
    rig.world.elsewhere(answered.threadId.value, "message.dispatch", "messageId" to "from-desktop", "text" to "One more thing")
    rig.world.elsewhere(pinned.threadId.value, "thread.pin", "orderKey" to "n")
    rig.pass(30_000)
    rig.online()
    assertEquals(listOf(answered, pinned).map { it to ActionPhase.Failed(ActionFailure.MovedOn, null) }, rig.core.actions.value.actions.map { it.ref to it.phase })
    assertEquals(ThreadListSection.Pinned, rig.section(pinned))
    assertTrue(rig.section(answered) != ThreadListSection.Settled)
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun aChangeFromTheDesktopAtTheSameTimeIsKeptBesideMine() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.host.faults.delay(2_000) { it.text.contains("thread.updated") }
    rig.world.elsewhere(ref.threadId.value, "thread.metadata.update", "title" to "Named on the desktop")
    rig.core.perform(ref, rig.tomorrow())
    rig.pass(5_000)
    assertEquals("Named on the desktop" to ThreadListSection.Snoozed, rig.row(ref)?.let { it.title to it.section })
    rig.world.elsewhere(ref.threadId.value, "thread.unsnooze")
    rig.pass(5_000)
    assertEquals(ThreadListSection.Active, rig.section(ref), "the newer choice wins once mine has landed")
  }

  @Test
  fun aKillRightAfterTheSwipeLosesNothing() = runTest {
    val rig = paired()
    val settled = rig.ref(1)
    val archived = rig.ref(3)
    rig.offline()
    rig.core.perform(settled, ThreadCommand.Settle)
    rig.core.perform(archived, ThreadCommand.Archive)
    rig.settle()
    rig.restart()
    assertEquals(Startup.Ready, rig.core.startup.value)
    assertEquals(ThreadListSection.Settled, rig.section(settled), "the first list already shows it")
    assertNull(rig.row(archived))
    rig.online()
    assertEquals(setOf<String?>("thread.settle", "thread.archive"), rig.sent().toSet())
    assertEquals(2, rig.sent().size)
    assertTrue(rig.core.actions.value.actions.isEmpty())
    rig.restart()
    rig.online()
    assertEquals(2, rig.sent().size, "what landed is not kept")
    assertNull(rig.row(archived))
    rig.assertQuiet()
  }

  @Test
  fun aLostAnswerNeverSettlesAThreadTwice() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    rig.core.perform(ref, ThreadCommand.Settle)
    rig.pass(50)
    assertEquals(listOf("thread.settle"), rig.sent())
    rig.host.refuseUpgrades = 503
    rig.kill()
    rig.world.elsewhere(ref.threadId.value, "thread.unsettle")
    rig.start()
    rig.online()
    assertEquals(listOf("thread.settle"), rig.sent())
    assertEquals(ThreadListSection.Active, rig.section(ref), "the desktop took it back since")
    assertTrue(rig.core.actions.value.actions.isEmpty())
  }

  @Test
  fun undoOfAnActionThatNeverLeftSendsNothing() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val before = rig.at(ref)
    rig.offline()
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.pass(3_000)
    assertNull(rig.core.undo(id))
    rig.settle()
    assertEquals(before, rig.at(ref))
    assertTrue(rig.core.actions.value.actions.isEmpty())
    rig.restart()
    assertEquals(before, rig.at(ref))
    rig.online()
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun undoOfARefusedActionEndsWithoutAWord() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val before = rig.at(ref)
    rig.host.faults.delay(300) { it.tag == "Exit" }
    rig.host.faults.delay(5_000) { it.text.contains("thread.updated") }
    rig.world.ask(ref.threadId.value, listOf("request-1" to "Run it?"))
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Settle))
    rig.pass(20)
    rig.core.undo(id)
    rig.pass(2_000)
    assertTrue(rig.core.actions.value.actions.isEmpty())
    assertEquals(before, rig.at(ref))
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun pairingAgainStillDeliversWhatWaits() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.offline()
    rig.core.perform(ref, ThreadCommand.Settle)
    rig.pass(3_000)
    rig.host.refuseUpgrades = null
    rig.pair()
    rig.pass(5_000)
    assertEquals(listOf("thread.settle"), rig.sent())
    assertEquals(ThreadListSection.Settled to false, rig.row(ref)?.let { it.section to it.pending })
  }

  @Test
  fun aForgottenHostTakesItsWaitingActionsAlong() = runTest {
    val rig = paired()
    rig.offline()
    rig.core.perform(rig.ref(1), ThreadCommand.Settle)
    rig.pass(3_000)
    rig.core.forget(rig.ref(1).environmentId)
    assertTrue(rig.core.actions.value.actions.isEmpty())
    assertNull(rig.core.actions.value.done)
    rig.host.refuseUpgrades = null
    rig.pair()
    rig.pass(5_000)
    rig.restart()
    rig.online()
    assertEquals(emptyList(), rig.sent())
  }

  @Test
  fun markUnreadFromTheOpenThreadStaysUnreadUntilItIsOpenedAgain() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    assertEquals(RowStatus.Idle, rig.row(ref)?.status)
    rig.core.perform(ref, ThreadCommand.MarkUnread)
    rig.pass(5_000)
    assertEquals(RowStatus.Done to true, rig.row(ref)?.let { it.status to it.unread })
    screen.leave()
    rig.pass()
    assertEquals(RowStatus.Done, rig.row(ref)?.status)
    rig.screen(ref)
    rig.pass(1_000)
    assertEquals(RowStatus.Idle, rig.row(ref)?.status)
  }

  @Test
  fun eachComputerGetsItsOwnActionsAndOneThatIsOffHoldsUpNoOther() = runTest {
    val rig = CoreRig(this)
    val awayHost = FakeHost(backgroundScope)
    val awayWorld = FakeWorld(awayHost, backgroundScope, environment = "env-away", origin = AWAY)
    fun hostOf(url: String) = if (AWAY.substringAfter("://") in url) awayHost else rig.host
    rig.http = HttpTransport { hostOf(it.url).execute(it) }
    rig.sockets = WireSocketFactory { url, headers, listener -> hostOf(url).open(url, headers, listener) }
    rig.start()
    rig.pair()
    assertIs<PairResult.Paired>(rig.core.pair(awayWorld.pairingLink))
    rig.pass()
    fun away(index: Int) = ThreadRef(EnvironmentId("env-away"), rig.ref(index).threadId)
    fun sentAway() = awayWorld.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" }
    rig.core.perform(rig.ref(1), ThreadCommand.Pin)
    rig.pass()
    rig.core.perform(away(1), ThreadCommand.Pin)
    rig.settle()
    assertEquals(listOf(away(1), rig.ref(1)), rig.core.threads.value.section(ThreadListSection.Pinned).map { it.ref })
    rig.pass()
    assertEquals(listOf<String?>("thread.pin") to listOf<String?>("thread.pin"), rig.sent() to sentAway())

    rig.offline()
    rig.core.perform(rig.ref(3), ThreadCommand.Settle)
    rig.core.perform(away(3), ThreadCommand.Settle)
    rig.pass(5_000)
    assertEquals(listOf(true, false), listOf(rig.ref(3), away(3)).map { rig.row(it)?.pending })
    assertEquals(listOf<String?>("thread.pin", "thread.settle"), sentAway())
    rig.online()
    assertEquals(listOf<String?>("thread.pin", "thread.settle"), rig.sent())
  }

  @Test
  fun oneActionMakesOneRowAgain() = runTest {
    val rig = paired()
    for (command in rig.commands()) {
      val before = rig.core.threads.value.rows
      rig.core.perform(rig.ref(2), command)
      rig.settle()
      val after = rig.core.threads.value.rows
      assertTrue(after.count { row -> before.none { it === row } } <= 1, "$command")
      rig.core.undo(assertNotNull(rig.core.actions.value.done).id)
      rig.pass()
    }
  }

  @Test
  fun aNewPinGoesOnTopOfTheOnesBeforeIt() = runTest {
    val rig = paired()
    for (index in listOf(1, 3, 2, 5)) {
      rig.core.perform(rig.ref(index), ThreadCommand.Pin)
      rig.settle()
    }
    fun pinned() = rig.core.threads.value.section(ThreadListSection.Pinned).map { it.ref }
    val order = listOf(5, 2, 3, 1).map(rig::ref)
    assertEquals(order, pinned())
    rig.pass()
    assertEquals(order, pinned())
  }

  @Test
  fun theChoicesFollowTheRowTheUserSees() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    fun ThreadChoices?.say() = this?.let { listOf(it.lead, it.pin, it.snooze, it.markUnread) }
    assertEquals(listOf(ThreadCommand.Settle, ThreadCommand.Pin, true, true), rig.core.choices(ref).say())
    rig.core.perform(ref, ThreadCommand.Settle)
    assertEquals(listOf(ThreadCommand.Unsettle, ThreadCommand.Pin, false, true), rig.core.choices(ref).say())
    rig.core.perform(ref, ThreadCommand.Pin)
    assertEquals(listOf(ThreadCommand.Settle, ThreadCommand.Unpin, true, true), rig.core.choices(ref).say())
    rig.core.perform(ref, rig.tomorrow())
    assertEquals(listOf(ThreadCommand.Wake, ThreadCommand.Unpin, true, true), rig.core.choices(ref).say())
    assertNull(rig.core.perform(ref, ThreadCommand.Unsettle), "nothing to do")
    rig.pass()
    assertEquals(listOf("thread.settle", "thread.pin", "thread.snooze"), rig.sent())
    rig.core.perform(ref, ThreadCommand.Archive)
    assertNull(rig.core.choices(ref))
  }

  private companion object {
    const val AWAY = "http://away.t3.local"
  }
}
