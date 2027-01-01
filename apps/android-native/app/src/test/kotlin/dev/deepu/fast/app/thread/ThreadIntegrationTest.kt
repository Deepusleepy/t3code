package dev.deepu.fast.app.thread

import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.ui.CompositionCounts
import dev.deepu.fast.app.ui.LocalCompositionCountsForTests
import kotlinx.coroutines.channels.Channel
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.*
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.picker.LiveModelControl
import dev.deepu.fast.app.picker.PickerWords
import dev.deepu.fast.app.picker.rememberLiveModelControl
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ThreadIntegrationTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val title = "Fix scroll jump"
  private val field get() = compose.onNodeWithTag(TEXT_BOX)

  @After fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  private fun waitFor(matcher: SemanticsMatcher) {
    rig.waitFor { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
  }

  private fun tap(matcher: SemanticsMatcher) {
    val enabled = matcher and hasClickAction() and isEnabled()
    waitFor(enabled)
    compose.onNode(enabled).performClick()
  }

  private fun tap(text: String) = tap(hasText(text))
  private fun button(label: String) = tap(hasContentDescription(label))

  private fun back() {
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
  }

  private fun show(core: T3Core): StateRestorationTester {
    val restore = StateRestorationTester(compose)
    val pairings = Pairings(core, scope)
    val shares = Shares(core, { null }, scope)
    val launches = MutableStateFlow(LaunchRequest(1))
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, shares, mutableIntStateOf(0), launches) } }
    return restore
  }

  @Test
  fun titleOpensDetailsAndChangesQuotesOnceIntoTheInboxThreadsExistingDraft() {
    rig.pair(title)
    val restore = show(rig.core)
    button("Inbox")
    tap(title)
    tap("Open thread")
    waitFor(hasTestTag(TEXT_BOX))
    field.performTextInput("Keep this")
    tap(title)
    waitFor(hasContentDescription("Close details"))
    for (label in listOf("Files", "Changes", "Pin", "Snooze…", "Settle")) rig.waitFor(label)
    tap("Changes")
    rig.waitFor("Uncommitted")
    restore.emulateSavedInstanceStateRestore()
    tap("Uncommitted")
    button("New line 1")
    tap("Comment")
    compose.onNode(hasSetTextAction()).performTextInput("Explain this")
    tap("Quote")
    waitFor(hasTestTag(TEXT_BOX) and hasText("Explain this", substring = true))
    val text = field.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
    assertTrue(text, text.startsWith("Keep this\n\nUncommitted"))
    assertEquals(1, text.split("Explain this").size - 1)
    assertEquals(1, text.split("Uncommitted").size - 1)
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    back()
    rig.waitFor("Inbox")
    back()
    rig.waitFor("Chats")
  }

  @Test
  fun streamingOnlyUpdatesTheTranscriptAndChangingThreadsClearsDetails() {
    val tokens = Channel<Unit>(Channel.UNLIMITED)
    val host = FakeHost(socketThread)
    val world = FakeWorld(host, socketThread, pace = { tokens.receive() })
    val core = T3Core(corePlatform(compose.activity.filesDir, InMemoryVault(), host, host, scope, { "test" }))
    core.startInFront()
    core.pairNow(world)
    val selected = mutableStateOf(ThreadRef(EnvironmentId(world.environment), ThreadId("thread-2")))
    val counts = CompositionCounts()
    compose.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalCompositionCountsForTests provides counts) {
          ThreadScreen(core, remember { WarmHandles(core) }, Route.Thread("same", selected.value),
            remember { mutableIntStateOf(0) }, null, {}, {}, {}, {}, {})
        }
      }
    }
    waitFor(hasTestTag(TEXT_BOX))
    field.performTextInput("Stream this reply")
    button("Send")
    waitFor(hasContentDescription("Stop"))
    val parts = listOf("ThreadChrome", "ThreadHeaderBar", "ConversationBar", "BottomPanels", "Composer")
    tokens.trySend(Unit)
    waitFor(hasText("Here is wha", substring = true))
    compose.runOnIdle {
      val view = compose.activity.window.decorView
      val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
      view.draw(android.graphics.Canvas(image))
      image.recycle()
    }
    val before = parts.associateWith { counts[it] }
    assertTrue(before.values.all { it > 0 })
    repeat(3) { tokens.trySend(Unit) }
    waitFor(hasText("Here is what changed. The list now", substring = true))
    assertEquals(before, parts.associateWith { counts[it] })
    tap(title)
    waitFor(hasContentDescription("Close details"))
    compose.runOnIdle { selected.value = selected.value.copy(threadId = ThreadId("thread-3")) }
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    compose.onNodeWithText("Files").assertDoesNotExist()
  }

  private fun openReplyMenu() {
    rig.pair(title)
    rig.show()
    tap(title)
    val message = SemanticsMatcher("Message actions") { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Message actions" }
    waitFor(message)
    compose.onAllNodes(message).onLast().performSemanticsAction(SemanticsActions.OnLongClick)
  }

  @Test
  fun addingACitationClosesTheMenuAndInsertsThePassageFromTheSheet() {
    openReplyMenu()
    tap("Add citation")
    compose.onNodeWithText("Select a passage to cite").assertIsDisplayed()
    compose.onNodeWithText("Copy message").assertDoesNotExist()
    tap("Add citation")
    compose.onNodeWithText("Select a passage to cite").assertDoesNotExist()
    field.assert(hasText("[Assistant quote](t3-citation://v1/", substring = true))
  }

  @Test
  fun aSubagentApprovalCanBeTappedWhileSelectingReplyText() {
    openReplyMenu()
    tap("Select text")
    waitFor(hasContentDescription("Copy all"))
    rig.world.nest("thread-4", "thread-2")
    rig.world.ask("thread-4", listOf("child" to "Deploy to staging?"))
    waitFor(hasText("Allow once"))
    compose.onNodeWithText("Allow once").assertIsDisplayed().performTouchInput { click() }
    rig.waitFor { "runtime-request.respond" in rig.committed() }
    val response = synchronized(rig.world) { rig.world.ledger.committed.values.single { it.string("type") == "runtime-request.respond" } }
    assertEquals("thread-4", response.string("threadId"))
    assertEquals("child", response.string("requestId"))
    compose.onNodeWithContentDescription("Copy all").assertIsDisplayed()
    back()
    compose.onNodeWithContentDescription("Copy all").assertDoesNotExist()
  }

  @Test
  fun switchingInTheThreadPreservesTypingAndStopRemainsReachable() {
    val ref = rig.pair(title)
    rig.show(dark = true)
    tap(title)
    waitFor(hasTestTag(TEXT_BOX))
    field.performTextInput("Keep typing")
    tap(hasContentDescription("Model, GPT-5.4", ignoreCase = true))
    tap("GPT-5.3")
    tap("Permissions")
    tap("Ask first")
    compose.onNodeWithText("Options").assertDoesNotExist()
    waitFor(hasText("Permissions") and hasText("Ask first") and isEnabled())
    button(PickerWords.CLOSE)
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && compose.onAllNodes(hasContentDescription("Model, GPT-5.3", ignoreCase = true)).fetchSemanticsNodes().isNotEmpty() }
    field.assert(hasText("Keep typing"))
    assertEquals(listOf("thread.model-selection.set", "thread.runtime-mode.set"), rig.committed())
    assertTrue(rig.world.ledger.texts().isEmpty())
    rig.world.work(ref.threadId.value)
    button("Thread actions")
    tap("Stop")
    rig.waitFor { "run.interrupt" in rig.committed() }
    field.assert(hasText("Keep typing"))
  }

  @Test
  fun olderHitWithMatchingIdsOnAnotherComputerKeepsItsOwnFilesAndChanges() {
    val remote = FakeHost(socketThread)
    val away = FakeWorld(remote, socketThread, environment = "away", origin = "http://away.t3.local")
    away.label = "Away laptop"
    away.files.write("/work/project-site/away.txt", "Remote file")
    away.elsewhere("thread-2", "thread.settle")
    away.elsewhere("thread-2", "thread.visit", "visitedAt" to "2026-12-15T00:00:00.000Z")
    away.olderBefore = "2026-12-15T00:00:00.000Z"
    fun host(url: String) = if ("away.t3.local" in url) remote else rig.host
    val sockets = WireSocketFactory { url, headers, listener -> host(url).open(url, headers, listener) }
    val http = HttpTransport { host(it.url).execute(it) }
    val core = T3Core(corePlatform(File(compose.activity.filesDir, "hosts"), InMemoryVault(), sockets, http, scope, { "test" }))
    core.startInFront()
    core.pairNow(rig.world)
    core.pairNow(away)
    rig.waitForCore {
      val hosts = core.environments.value
      hosts.size == 2 && hosts.all { it.link == LinkStatus.Online && core.shell(it.id)?.value?.confirmedSession != null }
    }
    val restore = show(core)
    button("Search chats")
    compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("Fix scroll")
    val remoteHit = hasText(title) and hasText("Away laptop", substring = true)
    waitFor(remoteHit)
    compose.onAllNodesWithText(title).assertCountEquals(2)
    tap(remoteHit)
    waitFor(hasTestTag(TEXT_BOX))
    val shell = checkNotNull(core.shell(EnvironmentId("away")))
    assertNull(checkNotNull(shell.value.state).threads["thread-2"])
    tap(hasContentDescription("Model, GPT-5.4", ignoreCase = true))
    assertNull(checkNotNull(shell.value.state).threads["thread-2"])
    tap("GPT-5.3")
    tap("Permissions")
    tap("Ask first")
    compose.onNodeWithText("Options").assertDoesNotExist()
    waitFor(hasText("Permissions") and hasText("Ask first") and isEnabled())
    button(PickerWords.CLOSE)
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && compose.onAllNodes(hasContentDescription("Model, GPT-5.3", ignoreCase = true)).fetchSemanticsNodes().isNotEmpty() }
    val limits = "server.getProviderRuntimeModeLimits"
    assertTrue(remote.requestsFor(limits).any { it.payload.string("cwd") == "/work/project-site" })
    assertTrue(rig.host.requestsFor(limits).isEmpty())
    val writes = listOf("thread.model-selection.set", "thread.runtime-mode.set")
    assertEquals(writes, synchronized(away) { away.ledger.committed.values.map { it.string("type") }.filter { it in writes } })
    assertTrue(synchronized(rig.world) { rig.world.ledger.committed.values.none { it.string("type") in writes } })
    assertTrue(remote.requestsFor("orchestration.getOlderSettledThreads").isEmpty())
    tap(title)
    tap("Files")
    rig.waitFor("away.txt")
    back()
    waitFor(hasTestTag(TEXT_BOX))
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    tap(title)
    tap("Changes")
    rig.waitFor("Uncommitted")
    restore.emulateSavedInstanceStateRestore()
    tap("Uncommitted")
    waitFor(hasContentDescription("New line 1"))
    assertTrue(remote.requestsFor("review.getDiffPreview").isNotEmpty())
    assertTrue(rig.host.requestsFor("review.getDiffPreview").isEmpty())
    back()
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    button("Thread actions")
    compose.onNodeWithText("Files").assertExists()
    tap("Changes")
    rig.waitFor("Uncommitted")
    back()
    waitFor(hasTestTag(TEXT_BOX))
    back()
    rig.waitFor("Chats")
  }

  @Test
  fun anOpenPickerRecoversWhenTheShellConfirmsAfterAnOlderThreadsDetail() {
    rig.world.elsewhere("thread-2", "thread.settle")
    rig.world.olderBefore = "2026-12-15T00:00:00.000Z"
    val ref = ThreadRef(rig.pair().environmentId, ThreadId("thread-2"))
    val shell = checkNotNull(rig.core.shell(ref.environmentId))
    val handle = rig.core.thread(ref)
    try {
      rig.waitForCore { handle.model.value.confirmedSession != null }
      val original = handle.model.value.confirmedSession
      val held = MutableStateFlow<HostStream?>(null)
      rig.host.onStream("orchestration.subscribeShell") { held.value = it }
      rig.host.killAll()
      rig.waitForCore {
        val session = handle.model.value.confirmedSession
        held.value != null && session != null && session !== original
      }
      assertNull(shell.value.confirmedSession)
      compose.setContent {
        FastThemeProvider { LiveModelControl(rememberLiveModelControl(rig.core, handle, resolveUnlisted = true), blocked = false) }
      }
      tap(hasContentDescription("Model, GPT-5.4", ignoreCase = true))
      rig.waitFor(PickerWords.DISCONNECTED)
      val limits = "server.getProviderRuntimeModeLimits"
      assertTrue(rig.host.requestsFor(limits).isEmpty())
      val stream = checkNotNull(held.value)
      stream.emit(HostWire.shellSynchronized(checkNotNull(shell.value.state).cursor.value))
      waitFor(hasText(PickerWords.PERMISSIONS) and isEnabled())
      assertNull(checkNotNull(shell.value.state).threads["thread-2"])
      assertEquals("/work/project-site", rig.host.requestsFor(limits).single().payload.string("cwd"))
      assertTrue(rig.committed().isEmpty())
    } finally {
      handle.close()
    }
  }

  @Test
  fun cancelThenBackRejectsALateDeleteAndClosesOnce() {
    val commands = mutableListOf<ThreadCommand>()
    var closes = 0
    compose.setContent {
      FastThemeProvider { RowMenu(title, title, null, { commands.add(it) }, { closes++ }, first = MenuStep.ConfirmDelete) }
    }
    compose.waitForIdle()
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    compose.mainClock.autoAdvance = false
    compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
    back()
    compose.mainClock.advanceTimeBy(80)
    assertTrue(dialog.isShowing)
    compose.onNodeWithText("Delete").performSemanticsAction(SemanticsActions.OnClick)
    compose.mainClock.autoAdvance = true
    compose.waitForIdle()
    assertFalse(dialog.isShowing)
    assertTrue(commands.isEmpty())
    assertEquals(1, closes)
  }

  @Test
  fun confirmingDeleteDispatchesOnceEvenBeforeTheNextFrame() {
    val commands = mutableListOf<ThreadCommand>()
    compose.setContent {
      FastThemeProvider { RowMenu(title, title, null, { commands.add(it) }, {}, first = MenuStep.ConfirmDelete) }
    }
    compose.waitForIdle()
    compose.mainClock.autoAdvance = false
    repeat(2) { compose.onNodeWithText("Delete").performSemanticsAction(SemanticsActions.OnClick) }
    assertEquals(listOf(ThreadCommand.Delete), commands)
    compose.mainClock.autoAdvance = true
  }

  @Test
  fun aDismissedPromptStaysHiddenAfterReopeningTheThread() {
    val ref = rig.pair(title)
    val config = rig.world.config()
    val settings = (config.getValue("settings") as JsonObject) + ("promptSuggestionsEnabled" to Json.parseToJsonElement("true"))
    rig.host.onStream("subscribeServerConfig") { rig.world.subscribeConfig(it, JsonObject(config + ("settings" to JsonObject(settings)))) }
    val run = rig.core.shell(ref.environmentId)!!.value.state!!.threads[ref.threadId.value]!!.latestRunId!!.value
    val offers = java.util.concurrent.atomic.AtomicInteger()
    rig.host.onStream("orchestration.subscribePromptSuggestion") {
      it.emit(Json.parseToJsonElement("""{"runId":"$run","text":"Review the patch"}"""))
      offers.incrementAndGet()
    }
    rig.show()
    tap(title)
    button("Dismiss suggestion")
    compose.onNodeWithText("Review the patch").assertDoesNotExist()
    back()
    tap(title)
    waitFor(hasTestTag(TEXT_BOX))
    rig.waitFor { offers.get() >= 2 }
    compose.onNodeWithText("Review the patch").assertDoesNotExist()
    field.performTextInput("/clear")
    tap(hasText("/clear") and !hasSetTextAction())
    waitFor(hasContentDescription("Choose project"))
    compose.onNode(hasContentDescription("Open the whole page")).assertDoesNotExist()
  }

  @Test
  fun backDismissesEachThreadSheetWithoutLeavingTheDraft() {
    rig.pair(title)
    rig.show()
    tap(title)
    waitFor(hasTestTag(TEXT_BOX))
    field.performTextInput("Keep this draft")
    field.assertIsFocused()
    val details = "Open thread details for $title"
    compose.onNodeWithContentDescription(details).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    button(details)
    waitFor(hasContentDescription("Close details"))
    back()
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    field.assert(hasText("Keep this draft"))
    button("Thread actions")
    waitFor(hasContentDescription("Copy title"))
    back()
    compose.onNodeWithContentDescription("Copy title").assertDoesNotExist()
    field.assert(hasText("Keep this draft"))
  }

  @Test
  fun panelAndMenuSharePinAndUnpin() {
    rig.pair(title)
    rig.show()
    tap(title)
    waitFor(hasTestTag(TEXT_BOX))
    tap(title)
    button("Close details")
    waitFor(hasTestTag(TEXT_BOX))
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    tap(title)
    tap("Pin")
    rig.waitFor { "thread.pin" in rig.committed() }
    button("Thread actions")
    tap("Unpin")
    rig.waitFor { "thread.unpin" in rig.committed() }
    tap(title)
    rig.waitFor("Pin")
    compose.mainClock.autoAdvance = false
    compose.onNodeWithText("Snooze…").performSemanticsAction(SemanticsActions.OnClick)
    compose.mainClock.advanceTimeBy(500)
    compose.mainClock.autoAdvance = true
    rig.waitFor("Snooze “$title”")
    back()
    waitFor(hasTestTag(TEXT_BOX))
  }
}
