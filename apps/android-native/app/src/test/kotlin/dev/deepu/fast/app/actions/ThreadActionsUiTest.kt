package dev.deepu.fast.app.actions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThreadActionsUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread)

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun archiveUndoRestoreAndRenameFromTheList() {
    val core = pairedCore()
    compose.setContent { FastThemeProvider { FastAppRoot(core, Pairings(core, scope), Shares(core, { null }, scope), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.waitUntil(WAIT_MS) { shows(TITLE) }

    menuOn(TITLE)
    compose.onNode(hasText("Archive")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Archived “$TITLE”") }
    assertEquals(false, shows(TITLE))

    compose.onNode(hasText("Undo")).performClick()
    compose.waitUntil(WAIT_MS) { shows(TITLE) && !core.actions.value.actions.any() }

    menuOn(TITLE)
    compose.onNode(hasText("Archive")).performClick()
    compose.waitUntil(WAIT_MS) { !shows(TITLE) && committed().count { it == "thread.archive" } == 2 }
    compose.onNode(hasContentDescription("Archived threads")).performClick()
    compose.waitUntil(WAIT_MS) { shows(TITLE) }
    compose.onNode(hasText(TITLE)).performClick()
    compose.onNode(hasText("Restore to the list")).performClick()
    compose.waitUntil(WAIT_MS) { !shows(TITLE) && shows("Restored “$TITLE”") }
    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    compose.waitUntil(WAIT_MS) { shows(TITLE) }

    menuOn(TITLE)
    compose.onNode(hasText("Rename")).performClick()
    compose.onNode(hasSetTextAction()).performTextReplacement(RENAMED)
    compose.onNode(hasText("Save")).performClick()
    compose.waitUntil(WAIT_MS) { shows(RENAMED) && !shows(TITLE) }
    compose.waitUntil(WAIT_MS) { committed().lastOrNull() == "thread.metadata.update" }
    assertEquals(listOf("thread.archive", "thread.unarchive", "thread.archive", "thread.unarchive", "thread.metadata.update"), committed())
  }

  @Test
  fun aFailedSetupSaysWhichStepFailedAndRetryRunsTheSameMessageAgain() {
    val core = pairedCore()
    val thread = core.threads.value.rows.first { it.title == TITLE }.ref.threadId.value
    host.onStream("subscribeWorktreeSetup") { it.emit(Json.parseToJsonElement(FAILED_SETUP)) }
    world.failSetup(thread, "Couldn't fetch main")
    compose.setContent { FastThemeProvider { FastAppRoot(core, Pairings(core, scope), Shares(core, { null }, scope), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.waitUntil(WAIT_MS) { shows(TITLE) }
    compose.onNode(hasText(TITLE)).performClick()
    compose.waitUntil(WAIT_MS) { shows("Worktree setup failed") && shows("Fetch base branch") && shows("network unreachable") }
    compose.onNode(hasText("Worktree not made", substring = true)).performClick()
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasText("Project: /", substring = true)).fetchSemanticsNodes().isNotEmpty() }

    compose.onNode(hasText("Retry")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Setting up worktree…") }
    assertEquals(false, shows("Retry") || shows("network unreachable"))
    val sent = synchronized(world) { world.ledger.committed.values.single { it.string("type") == "prepared-run.retry" } }
    assertEquals(thread, sent.string("threadId"))
  }

  private fun menuOn(title: String) {
    compose.onNode(hasText(title)).performTouchInput { longClick() }
    compose.waitUntil(WAIT_MS) { shows("Delete…") }
  }

  private fun pairedCore(): T3Core {
    val dir = File(compose.activity.filesDir, "actions").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking {
      withTimeout(WAIT_MS) {
        core.startup.first { it is Startup.Ready }
        check(core.pair(world.pairingLink) is PairResult.Paired)
        core.threads.first { list -> list.rows.any { it.title == TITLE } }
      }
    }
    return core
  }

  private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

  private fun committed(): List<String?> =
    synchronized(world) { world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" && it != "message.dispatch" } }

  private companion object {
    const val TITLE = "Fix scroll jump"
    const val RENAMED = "Scroll fix, take two"
    const val WAIT_MS = 15_000L
    const val FAILED_SETUP =
      """{"threadId":"t","phase":"failed","startedAt":"2026-12-15T08:00:00.000Z","endedAt":"2026-12-15T08:00:02.000Z","branch":null,"baseRef":"main",
      "worktreePath":null,"setupScript":null,"stages":[{"id":"fetch","status":"failed","startedAt":null,"endedAt":null,"percent":null,
      "detail":"network unreachable","tail":[]}],"error":null,"sequence":3}"""
  }
}
