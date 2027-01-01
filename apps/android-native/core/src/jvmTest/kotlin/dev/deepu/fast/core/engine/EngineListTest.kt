package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.present.Inbox
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineListTest {
  private val lifecycle = Trace("lifecycle")
  private val eightAm = 1_797_321_600_000L

  @Test
  fun liveRemovalWithoutPaginationConfirmsDepartureUntilTheThreadReturns() = runTest {
    val rig = EngineRig(this).start()
    rig.pass()
    val ref = assertNotNull(rig.row(T1)).ref
    assertNull(rig.engine.hostThreads.older)
    rig.shell.happen(Golden.values("shell/thread-removed").first().at(51))
    rig.pass()
    assertEquals(setOf(T1.value), rig.inbox().model.departures[ref.environmentId])
    rig.shell.happen(Golden.values("shell/thread-updated").first().at(52))
    rig.pass()
    assertEquals(ref, rig.row(T1)?.ref)
    assertNull(rig.inbox().model.departures[ref.environmentId])
    rig.assertQuiet()
  }

  @Test
  fun replayingAnOldRemovalCannotEraseTheTimestampNeededToUndoAnArchive() = runTest {
    val rig = EngineRig(this).start()
    rig.pass()
    val archive = Golden.values("shell/thread-archived-move").first()
    val remove = Golden.values("shell/thread-removed").first()
    val id = ThreadId("t1")
    rig.shell.happen(archive.at(51))
    rig.pass()
    val stamp = assertNotNull(rig.engine.archivedAt(id))
    rig.shell.happen(remove.at(50), remove.at(51))
    rig.pass()
    assertEquals(stamp, rig.engine.archivedAt(id))
    rig.shell.happen(remove.at(52))
    rig.pass()
    assertNull(rig.engine.archivedAt(id))
    rig.assertQuiet()
  }

  @Test
  fun archivePatchesKeepOmittedTimestampsAndReplaceExplicitOnesWithoutTheRow() = runTest {
    val rig = EngineRig(this).start()
    rig.pass()
    val id = ThreadId("t1")
    rig.shell.happen(Golden.values("shell/thread-archived-move").first().at(51))
    rig.pass()
    val stamp = assertNotNull(rig.engine.archivedAt(id))
    fun patch(fields: String) = json("""{"kind":"thread.patched","sequence":52,"location":"archive","threadId":"t1","patch":$fields}""")
    rig.shell.happen(patch("""{"title":"Renamed"}"""))
    rig.pass()
    assertEquals(stamp, rig.engine.archivedAt(id))
    rig.shell.happen(patch("""{"archivedAt":"2026-01-01T00:00:00.000Z"}""").at(53))
    rig.pass()
    assertEquals(1_767_225_600_000L, rig.engine.archivedAt(id)?.epochMs)
    rig.shell.happen(patch("""{"archivedAt":null}""").at(54))
    rig.pass()
    assertNull(rig.engine.archivedAt(id))
    rig.assertQuiet()
  }

  @Test
  fun losingAccessClearsTheArchiveTimesWithTheList() = runTest {
    val rig = EngineRig(this).start()
    rig.pass()
    val id = ThreadId("t1")
    rig.shell.happen(Golden.values("shell/thread-archived-move").first().at(51))
    rig.pass()
    assertNotNull(rig.engine.archivedAt(id))
    rig.shell.refusal = json("""{"_tag":"EnvironmentAuthorizationError"}""")
    rig.host.killAll()
    rig.pass(2_000)
    assertEquals(Freshness.Forbidden, rig.engine.shell.value.freshness)
    assertNull(rig.engine.shell.value.state)
    assertNull(rig.engine.archivedAt(id))
    rig.assertQuiet()
  }


  private fun EngineRig.inbox(): Inbox = Inbox.empty().next(listOf(engine.hostThreads), wallMs())

  private fun EngineRig.row(thread: ThreadId): ThreadListRow? = inbox().model.rows.firstOrNull { it.ref.threadId == thread }

  private fun snoozed(until: String, sequence: Long): JsonObject {
    val idle = ((Golden.values("shell/snapshot").first()["snapshot"] as JsonObject)["threads"] as JsonArray).first() as JsonObject
    return Golden.values("shell/thread-updated").first().replacing("thread", value = idle).replacing("thread", "snoozedUntil", value = until).at(sequence)
  }

  private fun renamed(title: String, sequence: Long): JsonObject = Golden.values("shell/project-updated").first().replacing("project", "title", value = title).at(sequence)

  @Test
  fun aSnoozedThreadWakesWithNoShellEvent() = runTest {
    val rig = EngineRig(this)
    rig.wallAheadMs = eightAm
    rig.start()
    rig.pass(1_000)
    rig.shell.happen(snoozed("2026-12-15T08:01:00.000Z", 41))
    rig.pass(100)
    assertEquals(ThreadListSection.Snoozed, assertNotNull(rig.row(T1)).section)
    assertEquals(eightAm + 60_000, rig.inbox().nextWakeAtMs)
    rig.pass(61_000)
    val woke = assertNotNull(rig.row(T1))
    assertEquals(RowStatus.Woke, woke.status)
    assertEquals(ThreadListSection.Active, woke.section)
    rig.assertQuiet()
  }

  @Test
  fun aProjectRenameReachesItsRowsAndTheOpenThreadsHeader() = runTest {
    val rig = EngineRig(this)
    rig.thread(lifecycle, through = 60)
    rig.start()
    rig.pass(1_000)
    assertEquals("App", assertNotNull(rig.row(T1)).projectTitle)
    val lease = rig.engine.lease(T1)
    rig.pass(1_000)
    assertEquals("App", lease.model.value.header.project, "opened after the list arrived")
    assertEquals(ThreadHeader("", "", "codex", "gpt-5.4", projectRoot = "/work/app", workspace = ThreadWorkspace.Checkout, runtime = RuntimeMode.ApprovalRequired, selection = dev.deepu.fast.core.domain.ModelSelection("codex", "gpt-5.4", dev.deepu.fast.core.domain.decodeOptions("""{"reasoningEffort":"high"}"""))), lease.model.value.header.copy(title = "", project = ""), "where it runs")
    rig.shell.happen(renamed("Web", 41))
    rig.pass(100)
    assertEquals("Web", assertNotNull(rig.row(T1)).projectTitle)
    assertEquals("Web", lease.model.value.header.project)
    rig.assertQuiet()
  }

  @Test
  fun anUnsentMessageForAThreadTheListDoesNotHoldGetsItsOwnRow() = runTest {
    val rig = EngineRig(this)
    val unlisted = ThreadId("t9")
    rig.thread(lifecycle, through = 60, id = unlisted)
    rig.start()
    val lease = rig.engine.lease(unlisted)
    rig.pass(1_000)
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.pass(50)
    assertIs<IntentResult.Sent>(lease.submit(ThreadIntent.Send("held", emptyList(), SendMode.Auto, 1)))
    rig.pass(50)
    val row = assertNotNull(rig.row(unlisted))
    assertEquals(ThreadListSection.Unsent, row.section)
    assertNull(row.title)
    assertEquals(ThreadListSection.Active, assertNotNull(rig.row(T1)).section)
    rig.assertQuiet()
  }

  @Test
  fun whatStillArrivesForAnAskThatWasGivenUpTouchesNothing() = runTest {
    val rig = EngineRig(this)
    rig.start()
    rig.pass(1_000)
    rig.owners.holding = true
    val unreadable = Golden.values("shell/snapshot-required").first()
    rig.shell.happen(*Array(rig.limits.rejections + 1) { unreadable })
    rig.pass(10)
    val moved = Golden.values("shell/thread-archived-move").first()
    rig.shell.happen(moved)
    rig.pass(10)
    rig.owners.release()
    rig.testRunCurrent()
    assertEquals(2, rig.portSubscribes.count { it.first == SubscribeWire.SHELL })
    assertNull(rig.engine.archivedAt(ThreadId(assertNotNull(moved.obj("thread")?.string("id")))))
  }
}
