package dev.deepu.fast.app.home

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.*
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeWorld
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SelectionBarTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  private fun click(label: String) = compose.onNodeWithText(label).performClick()

  @Test fun homeSelectionTogglesRowsAndBackRestoresNavigation() {
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithText("Fix scroll jump").performTouchInput { longClick() }
    click("Select threads")
    rig.waitFor("1 selected")
    compose.onAllNodes(isToggleable() and isOff())[0].performClick()
    rig.waitFor("2 selected")
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.onNodeWithText("2 selected").assertDoesNotExist()
    click("Fix scroll jump")
    rig.waitFor { compose.onAllNodesWithContentDescription("Thread actions").fetchSemanticsNodes().isNotEmpty() }
  }

  @Test fun filteringPrunesSelectionAndInvalidatesOpenConfirmations() {
    val refs = List(3) { ThreadRef(EnvironmentId("home"), ThreadId("$it")) }
    var selected by mutableStateOf(refs.take(2).toSet())
    var visible by mutableStateOf(refs.toSet())
    val calls = mutableListOf<ThreadRef>()
    val runner = BulkThreadActions { ref, _ -> calls += ref; BulkUndo {} }
    compose.setContent { FastThemeProvider(false) { ThreadSelectionBar(runner, selected, visible, { selected = it }) } }
    click("Archive")
    compose.runOnIdle { visible = refs.drop(1).toSet() }
    compose.onNodeWithText("Archive threads").assertDoesNotExist()
    compose.runOnIdle { assertEquals(setOf(refs[1]), selected) }
    click("Select all visible")
    compose.runOnIdle { assertEquals(visible, selected) }
    click("Archive")
    click("Archive threads")
    rig.waitFor("2 succeeded · 0 failed")
    assertEquals(visible, calls.toSet())
  }

  @Test fun selectAllSnoozeRetryAndUndo() {
    val refs = List(3) { ThreadRef(EnvironmentId("home"), ThreadId("$it")) }
    val calls = mutableListOf<ThreadRef>()
    val undone = mutableListOf<ThreadRef>()
    val gate = CompletableDeferred<Unit>()
    val runner = BulkThreadActions { ref, command ->
      assertTrue(command is ThreadCommand.Snooze)
      calls += ref
      if (ref == refs.last() && calls.size == 3) {
        gate.await()
        error("Offline")
      }
      BulkUndo { undone += ref }
    }
    var selected by mutableStateOf(setOf(refs.first()))
    compose.setContent {
      FastThemeProvider(true) {
        CompositionLocalProvider(LocalGlass provides GlassEnvironment.Frosted) {
          ThreadSelectionBar(runner, selected, refs.toSet(), { selected = it })
        }
      }
    }
    click("Select all visible")
    compose.onNodeWithText("3 selected").assertIsDisplayed()
    click("Snooze")
    click("Tomorrow")
    compose.onNodeWithText("2 of 3").assertIsDisplayed()
    gate.complete(Unit)
    rig.waitFor("2 succeeded · 1 failed")
    click("Retry failed")
    rig.waitFor("3 succeeded · 0 failed")
    assertEquals(refs + refs.last(), calls)
    click("Undo")
    rig.waitFor("3 undone · 0 failed")
    assertEquals(refs, undone)
    compose.onNodeWithContentDescription("Clear selection").performClick()
    compose.runOnIdle { assertTrue(selected.isEmpty()) }
  }

  @Test fun confirmationKeepsItsTargetsAndCancelStopsRemainingThreads() {
    val refs = List(7) { ThreadRef(EnvironmentId("home"), ThreadId("$it")) }
    var selected by mutableStateOf(refs.take(6).toSet())
    val calls = mutableListOf<ThreadRef>()
    val gate = CompletableDeferred<Unit>()
    val undone = mutableSetOf<ThreadRef>()
    val runner = BulkThreadActions { ref, _ ->
      calls += ref
      gate.await()
      BulkUndo { undone += ref }
    }
    compose.setContent { FastThemeProvider(false) { ThreadSelectionBar(runner, selected, refs.toSet(), { selected = it }) } }
    click("Settle")
    compose.runOnIdle { selected = setOf(refs.last()) }
    compose.onNodeWithText("Settle 6 selected?").assertIsDisplayed()
    click("Settle threads")
    rig.waitFor("0 of 6")
    click("Cancel")
    gate.complete(Unit)
    rig.waitFor("4 succeeded · 2 failed")
    assertEquals(refs.take(4), calls)
    click("Undo")
    rig.waitFor("4 undone · 0 failed")
    assertEquals(refs.take(4).toSet(), undone)
    click("Done")
    compose.runOnIdle { selected = setOf(refs.last()) }
    rig.waitFor("1 selected")
    click("Archive")
    compose.runOnIdle { selected = emptySet() }
    compose.onNodeWithText("Archive threads").assertDoesNotExist()
    compose.runOnIdle { selected = setOf(refs.first()) }
    compose.onNodeWithText("Archive threads").assertDoesNotExist()
  }

  private fun row(ref: ThreadRef) = checkNotNull(rig.core.shell(ref.environmentId)?.value?.state?.threads?.get(ref.threadId.value))

  @Test fun pairedBatchRestoresSnoozePinSettleAndUnpinWithoutWakingPinnedThreads() = runBlocking {
    rig.host.latencyMs = 0
    rig.pair()
    val refs = FakeWorld.TITLES.slice(1..2).map(rig::refOf)
    val actions = BulkThreadActions(rig.core)
    val tomorrow = System.currentTimeMillis() + 86_400_000
    suspend fun apply(command: ThreadCommand) = actions.run(refs, command).also {
      assertEquals("$command: ${it.failed}", refs.toSet(), it.succeeded)
    }
    suspend fun undo(result: BulkResult) {
      val restored = actions.undo(result)
      assertEquals("${result.command}: ${restored.failed}", refs.toSet(), restored.succeeded)
    }
    undo(apply(ThreadCommand.Snooze(tomorrow)))
    assertTrue(refs.none { row(it).snoozedUntil.isPresent })
    for (ref in refs) rig.world.elsewhere(ref.threadId.value, "thread.snooze", "snoozedUntil" to "2020-01-01T00:00:00Z")
    rig.waitForCore { refs.all { row(it).snoozedUntil.isPresent } }
    undo(apply(ThreadCommand.Pin))
    assertTrue(refs.none { row(it).snoozedUntil.isPresent })
    assertEquals(refs.size, rig.committed().count { it == "thread.snooze" })
    apply(ThreadCommand.Snooze(tomorrow))
    undo(apply(ThreadCommand.Pin))
    assertTrue(refs.all { !row(it).pinnedAt.isPresent && row(it).snoozedUntil.epochMs == tomorrow })
    apply(ThreadCommand.Pin)
    apply(ThreadCommand.Snooze(tomorrow))
    for (command in listOf(ThreadCommand.Unpin, ThreadCommand.Settle, ThreadCommand.Snooze(tomorrow + 60000))) {
      undo(apply(command))
      assertTrue(refs.all { row(it).pinnedAt.isPresent && row(it).snoozedUntil.epochMs == tomorrow })
    }
  }

  @Test fun undoLeavesANewerPinAtTheSamePlacementAlone() = runBlocking {
    rig.pair()
    val refs = FakeWorld.TITLES.slice(1..2).map(rig::refOf)
    val actions = BulkThreadActions(rig.core)
    val result = actions.run(refs, ThreadCommand.Pin)
    val changed = refs.first()
    val stamp = row(changed).pinnedAt
    rig.world.elsewhere(changed.threadId.value, "thread.unpin")
    rig.world.elsewhere(changed.threadId.value, "thread.pin", "orderKey" to "z")
    rig.waitForCore { row(changed).pinnedAt.isPresent && row(changed).pinnedAt != stamp }
    val undo = actions.undo(result)
    assertEquals(setOf(changed), undo.failed.keys)
    assertEquals(setOf(refs.last()), undo.succeeded)
    assertEquals("z", row(changed).pinOrderKey)
    assertEquals(1, rig.committed().count { it == "thread.unpin" })
  }

  @Test fun retryKeepsTheOriginalWireCommandAndDoesNotRepeatSuccesses() = runBlocking {
    val ref = rig.pair()
    val actions = BulkThreadActions(rig.core)
    rig.waitForCore { rig.core.shell(ref.environmentId)?.value?.confirmedSession != null }
    rig.host.denied = setOf(CommandLedger.DISPATCH)
    val failed = actions.run(setOf(ref), ThreadCommand.Pin)
    assertEquals(setOf(ref), failed.failed.keys)
    val id = rig.core.actions.value.actions.single().id
    rig.host.denied = emptySet()
    assertEquals(setOf(ref), actions.retryFailed(failed).succeeded)
    val requests = rig.host.requestsFor(CommandLedger.DISPATCH)
    assertEquals(2, requests.size)
    assertTrue(requests.all { it.payload["type"] == kotlinx.serialization.json.JsonPrimitive("thread.pin") })
    assertNotNull(requests.first().payload["commandId"])
    assertEquals(requests.first().payload["commandId"], requests.last().payload["commandId"])
    assertNull(rig.core.actions.value.of(id))
  }

  @Test fun fourOfflineThreadsCannotHoldUpTheOtherComputer() = runBlocking {
    val hosts = PairedProjects()
    try {
      val core = hosts.start(compose.activity.filesDir)
      val offline = hosts.desk.threadIds.take(4).map { ThreadRef(EnvironmentId(hosts.desk.environment), ThreadId(it)) }
      val online = ThreadRef(EnvironmentId(hosts.away.environment), offline.first().threadId)
      rig.waitForCore { (offline + online).all { core.choices(it) != null } }
      hosts.local.refuseUpgrades = 503
      hosts.local.killAll()
      val progress = mutableListOf<BulkProgress>()
      val result = withTimeout(AppRig.WAIT_MS) { BulkThreadActions(core).run(offline + online, ThreadCommand.Pin, progress::add) }
      assertEquals(offline.toSet(), result.queued)
      assertEquals(setOf(online), result.succeeded)
      assertEquals(listOf("thread.pin"), hosts.away.ledger.kinds())
      assertEquals(BulkProgress(5, 5), progress.last())
    } finally {
      hosts.close()
    }
  }

  @Test fun archiveAndUndoReachEveryPairedThread() {
    rig.host.latencyMs = 0
    rig.pair()
    val rows = rig.core.threads.value.rows.filter { rig.core.choices(it.ref)?.archiveBlock == null }.take(2)
    assertEquals(2, rows.size)
    val selected = rows.mapTo(linkedSetOf()) { it.ref }
    compose.setContent { FastThemeProvider(false) { ThreadSelectionBar(rig.core, selected, rows, {}) } }
    click("Archive")
    click("Archive threads")
    compose.waitForIdle()
    rig.waitFor("2 succeeded · 0 failed")
    assertEquals(2, rig.committed().count { it == "thread.archive" })
    click("Undo")
    rig.waitFor("2 undone · 0 failed")
    assertEquals(2, rig.committed().count { it == "thread.unarchive" })
  }
}
