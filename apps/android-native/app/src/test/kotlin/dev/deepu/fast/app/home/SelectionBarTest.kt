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
import kotlinx.coroutines.CompletableDeferred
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
    println(compose.onRoot().printToString())
    println(calls)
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
    println(compose.onRoot().printToString())
    println(rig.committed())
    rig.waitFor("2 succeeded · 0 failed")
    assertEquals(2, rig.committed().count { it == "thread.archive" })
    click("Undo")
    rig.waitFor("2 undone · 0 failed")
    assertEquals(2, rig.committed().count { it == "thread.unarchive" })
  }
}
