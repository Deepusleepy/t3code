package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ArchivedState
import dev.deepu.fast.core.actions.StopOutcome
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadActionsTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun TestScope.lists(rig: CoreRig): List<ThreadListModel> {
    val seen = ArrayList<ThreadListModel>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it } }
    return seen
  }

  private fun CoreRig.row(ref: ThreadRef): ThreadListRow? = core.threads.value.rows.firstOrNull { it.ref == ref }

  private fun CoreRig.streamLate() = host.faults.delay(3_000) { it.text.contains("thread.updated") || it.text.contains("thread.removed") }

  private fun CoreRig.committed(): List<String?> = world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" }

  @Test
  fun archivedRowLeavesOnTheTapAndStaysGoneUntilTheHostSaysSo() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val seen = lists(rig)
    rig.streamLate()
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
    rig.settle()
    assertNull(rig.row(ref))
    assertEquals(ActionPhase.Sending, rig.core.actions.value.of(id)?.phase)
    assertEquals("Fix scroll jump", rig.core.actions.value.of(id)?.title)
    rig.pass(100)
    assertNull(rig.core.actions.value.of(id))
    assertNull(rig.row(ref))
    rig.pass(5_000)
    assertNull(rig.row(ref))
    assertTrue(rig.core.actions.value.pending.isEmpty())
    val gone = seen.indexOfFirst { list -> list.rows.none { it.ref == ref } }
    assertTrue(gone >= 0 && seen.drop(gone).all { list -> list.rows.none { it.ref == ref } })
    assertEquals(listOf("thread.archive"), rig.committed())
    rig.assertQuiet()
  }

  @Test
  fun aRefusedArchivePutsTheRowBackAndSaysWhy() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    CommandLedger(rig.host) { CommandLedger.refusal(it) }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Archive))
    rig.settle()
    assertNull(rig.row(ref))
    rig.pass()
    assertEquals("Fix scroll jump", rig.row(ref)?.title)
    assertFalse(rig.row(ref)!!.pending)
    assertEquals(ActionPhase.Failed(ActionFailure.Refused, "Command rejected"), rig.core.actions.value.of(id)?.phase)
    rig.core.dismissAction(id)
    assertNull(rig.core.actions.value.of(id))
    rig.assertQuiet()
  }

  @Test
  fun aRefusedDeleteBringsTheThreadBack() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    CommandLedger(rig.host) { CommandLedger.refusal(it) }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Delete))
    rig.settle()
    assertNull(rig.row(ref))
    rig.pass()
    assertNotNull(rig.row(ref))
    assertEquals(ActionFailure.Refused, (rig.core.actions.value.of(id)?.phase as ActionPhase.Failed).reason)
  }

  @Test
  fun aDeletedThreadLeavesAtOnceAndTheHostRemovesIt() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.streamLate()
    assertNotNull(rig.core.perform(ref, ThreadCommand.Delete))
    rig.settle()
    assertNull(rig.row(ref))
    rig.pass(5_000)
    assertNull(rig.row(ref))
    assertTrue(rig.core.actions.value.pending.isEmpty())
    assertEquals(listOf("thread.delete"), rig.committed())
    rig.assertQuiet()
  }

  @Test
  fun aRenameShowsAtOnceAndNeverFlicksBack() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val seen = lists(rig)
    rig.streamLate()
    assertNull(rig.core.perform(ref, ThreadCommand.Rename("  Fix scroll jump ")))
    assertNotNull(rig.core.perform(ref, ThreadCommand.Rename("Scroll fix, take two")))
    rig.settle()
    assertEquals("Scroll fix, take two" to false, rig.row(ref)?.let { it.title to it.pending })
    rig.pass(100)
    assertEquals("Scroll fix, take two" to false, rig.row(ref)?.let { it.title to it.pending })
    rig.pass(5_000)
    assertEquals("Scroll fix, take two" to false, rig.row(ref)?.let { it.title to it.pending })
    assertTrue(rig.core.actions.value.pending.isEmpty())
    val titles = seen.mapNotNull { list -> list.rows.firstOrNull { it.ref == ref }?.title }
    val renamed = titles.indexOf("Scroll fix, take two")
    assertTrue(renamed >= 0 && titles.drop(renamed).all { it == "Scroll fix, take two" })
    rig.assertQuiet()
  }

  @Test
  fun offlineItSaysSoAndRetryLandsOnceUnderTheSameCommand() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass()
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Rename("Scroll fix")))
    rig.settle()
    assertEquals("Scroll fix", rig.row(ref)?.title)
    rig.pass(11_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Offline, null), rig.core.actions.value.of(id)?.phase)
    assertEquals("Fix scroll jump", rig.row(ref)?.title)
    val commandId = rig.core.actions.value.of(id)!!.commandId
    rig.host.refuseUpgrades = null
    rig.core.retryAction(id)
    rig.settle()
    assertEquals("Scroll fix", rig.row(ref)?.title)
    rig.pass(11_000)
    assertNull(rig.core.actions.value.of(id))
    assertEquals("Scroll fix", rig.row(ref)?.title)
    assertEquals(listOf(commandId), rig.host.requestsFor(CommandLedger.DISPATCH).map { it.payload.string("commandId") }.filter { it == commandId })
    assertEquals(listOf("thread.metadata.update"), rig.committed())
  }

  @Test
  fun retryAfterARefusalSendsANewCommandTheHostCanAccept() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    var refuse = true
    val ledger = CommandLedger(rig.host) { if (refuse) CommandLedger.refusal(it) else null }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Rename("Scroll fix")))
    rig.pass()
    assertEquals(ActionFailure.Refused, (rig.core.actions.value.of(id)?.phase as ActionPhase.Failed).reason)
    refuse = false
    rig.core.retryAction(id)
    rig.pass()
    assertNull(rig.core.actions.value.of(id))
    val sent = rig.host.requestsFor(CommandLedger.DISPATCH).map { it.payload.string("commandId") }
    assertEquals(2, sent.toSet().size)
    assertEquals(listOf(sent.last()), ledger.committed.keys.toList())
  }

  @Test
  fun anArchivedReadThatLeftBeforeAnUnarchiveDoesNotBringTheThreadBack() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.core.perform(ref, ThreadCommand.Archive)
    rig.pass()
    val archived = rig.core.archived(env)
    rig.pass()
    assertEquals(listOf("Fix scroll jump"), archived.model.value.rows.map { it.title })
    rig.host.faults.delay(2_000) { it.tag == "Exit" && it.text.contains("Fix scroll jump") }
    archived.refresh()
    rig.pass(50)
    assertNotNull(rig.core.perform(ref, ThreadCommand.Unarchive))
    rig.pass(200)
    assertEquals(emptyList(), archived.model.value.rows)
    rig.pass(3_000)
    assertEquals(ArchivedState.Ready, archived.model.value.state)
    assertEquals(emptyList(), archived.model.value.rows)
    archived.close()
  }

  @Test
  fun theArchivedListTakesAThreadBackToTheListAtOnce() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    rig.core.perform(ref, ThreadCommand.Archive)
    rig.pass()
    val archived = rig.core.archived(env)
    rig.pass()
    assertEquals(ArchivedState.Ready, archived.model.value.state)
    assertEquals(listOf("Fix scroll jump"), archived.model.value.rows.map { it.title })
    rig.streamLate()
    assertNotNull(rig.core.perform(ref, ThreadCommand.Unarchive))
    rig.settle()
    assertEquals(emptyList(), archived.model.value.rows)
    assertEquals("Fix scroll jump" to false, rig.row(ref)?.let { it.title to it.pending })
    rig.pass(100)
    assertEquals(emptyList(), archived.model.value.rows)
    assertEquals(false, rig.row(ref)?.pending)
    rig.pass(5_000)
    assertEquals(emptyList(), archived.model.value.rows)
    assertEquals(false, rig.row(ref)?.pending)
    assertTrue(rig.core.actions.value.pending.isEmpty())
    archived.refresh()
    rig.pass()
    assertEquals(emptyList(), archived.model.value.rows)
    archived.close()
    assertEquals(listOf("thread.archive", "thread.unarchive"), rig.committed())
    rig.assertQuiet()
  }

  @Test
  fun anArchiveWhileTheArchivedListIsOpenAppearsThere() = runTest {
    val rig = paired()
    val archived = rig.core.archived(env)
    rig.pass()
    assertEquals(emptyList(), archived.model.value.rows)
    val project = assertNotNull(rig.row(rig.ref(3))).projectTitle
    rig.core.perform(rig.ref(3), ThreadCommand.Archive)
    rig.settle()
    assertEquals(listOf(project), archived.model.value.rows.map { it.projectTitle })
    assertEquals(listOf("Keep drafts" to false), archived.model.value.rows.map { it.title to it.pending })
    rig.pass()
    assertEquals(listOf("Keep drafts" to false), archived.model.value.rows.map { it.title to it.pending })
    archived.close()
  }

  @Test
  fun forceStopSaysWhatTheHostDid() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.ForceStop(null)))
    rig.pass()
    assertEquals(ActionPhase.Stopped(StopOutcome.Killed, 0), rig.core.actions.value.of(id)?.phase)
    assertEquals(1, rig.host.requestsFor("orchestration.forceStopThread").size)
    rig.core.dismissAction(id)
    assertTrue(rig.core.actions.value.actions.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aDeleteWhoseReplyWasLostStaysUnconfirmedWhenItsRetryCannotReachTheHost() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("\"sequence\"") }
    val id = assertNotNull(rig.core.perform(ref, ThreadCommand.Delete))
    rig.pass(50)
    rig.host.refuseUpgrades = 503
    rig.host.connections.last().kill()
    rig.pass(11_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Unconfirmed, null), rig.core.actions.value.of(id)?.phase)
    rig.core.retryAction(id)
    rig.pass(11_000)
    assertEquals(ActionPhase.Failed(ActionFailure.Unconfirmed, null), rig.core.actions.value.of(id)?.phase)
    rig.host.refuseUpgrades = null
    rig.core.retryAction(id)
    rig.pass(11_000)
    assertNull(rig.core.actions.value.of(id))
    assertNull(rig.row(ref))
    assertEquals(listOf("thread.delete"), rig.committed())
  }
}
