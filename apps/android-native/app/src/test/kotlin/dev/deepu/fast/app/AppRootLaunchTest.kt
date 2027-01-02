package dev.deepu.fast.app

import android.Manifest
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.notify.AttentionNotifier
import dev.deepu.fast.app.notify.NotificationIntents
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.app.widget.WidgetRenderer
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.app.theme.withPalette
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppRootLaunchTest {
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

  private fun back() {
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
  }

  private fun showPairedShell(initial: LaunchRequest = LaunchRequest(1)): MutableStateFlow<LaunchRequest> {
    val core = AndroidCore(readyCore(), LazyTransport())
    core.pairNow(world)
    val launches = MutableStateFlow(initial)
    val pairings = Pairings(core, scope)
    val shares = noShares(core)
    compose.setContent { FastAppRoot(core, pairings, shares, mutableIntStateOf(0), launches) }
    return launches
  }

  @Test
  @OptIn(ExperimentalTestApi::class)
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun linksAndKeyboardRespectDraftsTerminalAndThePalette() {
    fun request(seq: Long, route: String) = LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://$route")), seq)
    fun shortcut(key: Key) = compose.onRoot().performKeyInput {
      keyDown(Key.CtrlLeft)
      pressKey(key)
      keyUp(Key.CtrlLeft)
    }
    val launches = showPairedShell(request(1, "new?prompt=Check+logs&project=project-site"))
    compose.waitUntil(WAIT_MS) { shows("Marketing site") && shows("Check logs") }
    compose.onNode(hasSetTextAction() and hasText("Check logs")).performTextReplacement("Still editing")
    shortcut(Key.N)
    shortcut(Key.F)
    shortcut(Key.One)
    compose.onNode(hasSetTextAction() and hasText("Still editing")).assertIsFocused()
    back()
    shortcut(Key.K)
    val search = hasContentDescription("Search everything")
    compose.onNode(search).assertExists()
    shortcut(Key.N)
    compose.onNode(search).assertExists()
    back()
    launches.value = request(2, "threads/${FakeWorld.ENVIRONMENT}/thread-2?prompt=Follow+up")
    compose.waitUntil(WAIT_MS) { shows("Follow up") }
    launches.value = request(3, "terminal/${FakeWorld.ENVIRONMENT}/thread-2?terminalId=console")
    compose.waitUntil(WAIT_MS) { shows("Terminal") }
    shortcut(Key.K)
    compose.onNode(search).assertDoesNotExist()
    back()
    compose.waitUntil(WAIT_MS) { shows("Follow up") }
    assertTrue(dispatched().isEmpty())
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun returningThroughALinkReusesTheThreadAndKeepsEdits() {
    fun request(seq: Long, route: String) = LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://$route")), seq)
    val thread = "threads/${FakeWorld.ENVIRONMENT}/thread-2"
    val launches = showPairedShell(request(1, "$thread?prompt=First"))
    compose.waitUntil(WAIT_MS) { shows("First") }
    launches.value = request(2, "terminal/${FakeWorld.ENVIRONMENT}/thread-2?terminalId=console")
    compose.waitUntil(WAIT_MS) { shows("Terminal") }
    launches.value = request(3, thread)
    compose.waitUntil(WAIT_MS) { shows("First") && !shows("Terminal") }
    compose.onNode(hasSetTextAction() and hasText("First")).performTextReplacement("Second draft")
    back()
    compose.waitUntil(WAIT_MS) { shows("Chats") }
    launches.value = request(4, thread)
    compose.waitUntil(WAIT_MS) { shows("Second draft") }
    assertTrue(dispatched().isEmpty())
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun terminalLinksNeverSendShellCreationOptionsOnWritableHosts() {
    world.scopes += " terminal:read terminal:operate"
    host.onStream("subscribeTerminalMetadata") {}
    host.onStream("terminal.attach") {}
    fun link(seq: Long, query: String) = LaunchRequest.from(Intent(Intent.ACTION_VIEW,
      Uri.parse("t3code://terminal/${FakeWorld.ENVIRONMENT}/thread-2$query")), seq)
    val launches = showPairedShell(link(1, "?terminalId=missing"))
    compose.waitUntil(WAIT_MS) { host.requestsFor("terminal.attach").isNotEmpty() }
    back()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    launches.value = link(2, "")
    compose.waitUntil(WAIT_MS) { host.requestsFor("terminal.attach").size >= 2 }
    val payloads = host.requestsFor("terminal.attach").map { it.payload }
    assertEquals(listOf("missing", "term-1"), payloads.map { it.string("terminalId") })
    assertTrue(payloads.none { "cwd" in it || "worktreePath" in it || "restartIfNotRunning" in it })
  }

  @Test
  fun widgetCreatesADraftOnColdAndWarmLaunchAndOpensItsThread() {
    val task = Intent(Intent.ACTION_VIEW, Uri.parse(WidgetRenderer.NEW_TASK))
    val launches = showPairedShell(LaunchRequest.from(task, 1))
    compose.waitUntil(WAIT_MS) { shows("New thread") }
    back()
    val ref = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-2"))
    launches.value = LaunchRequest.from(Intent(Intent.ACTION_VIEW, NotificationIntents.uri(ref)), 2)
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") && !shows("Chats") }
    launches.value = LaunchRequest.from(task, 3)
    compose.waitUntil(WAIT_MS) { shows("New thread") }
    back()
    compose.onNode(hasContentDescription("Open thread details for Fix scroll jump")).assertExists()
    assertFalse(LaunchRequest.from(task.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY), 4).newChat)
    assertTrue(dispatched().isEmpty())
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun externalThreadLaunchClearsHomeEditorAndBackReturnsDirectlyToChats() {
    val launches = showPairedShell()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    compose.onNode(hasContentDescription("Groups and actions")).performClick()
    compose.onNode(hasText("Command palette")).performClick()
    compose.onNode(hasText("Customize tabs")).performClick()
    val editor = hasContentDescription("Close tab editor")
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(editor).fetchSemanticsNodes().isNotEmpty() }
    val ref = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-2"))
    launches.value = LaunchRequest.from(Intent(Intent.ACTION_VIEW, NotificationIntents.uri(ref)), 2)
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") && !shows("Chats") }
    compose.onNode(editor).assertDoesNotExist()
    back()
    compose.waitUntil(WAIT_MS) { shows("Chats") }
    compose.onNode(editor).assertDoesNotExist()
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun settingsOpensTabEditorAndWidgetLaunchDismissesItWithoutReopeningOnBack() {
    val launches = showPairedShell()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Navigation tabs"))
    compose.onNode(hasText("Navigation tabs")).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Customize tabs"))
    compose.onNode(hasText("Customize tabs")).performClick()
    val editor = hasContentDescription("Close tab editor")
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasContentDescription("Show Inbox in tab bar")).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(editor).assertExists()
    launches.value = LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse(WidgetRenderer.NEW_TASK)), 2)
    compose.waitUntil(WAIT_MS) { shows("New thread") }
    compose.onNode(editor).assertDoesNotExist()
    back()
    compose.onNode(hasText("Navigation tabs")).assertExists()
    compose.onNode(editor).assertDoesNotExist()
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun paletteCanReplaceInboxWithIssuesInTheTabBar() {
    showPairedShell()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    compose.onNode(hasContentDescription("Groups and actions")).performClick()
    compose.onNode(hasText("Command palette")).performClick()
    compose.onNode(hasText("Customize tabs")).performClick()
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasContentDescription("Show Inbox in tab bar")).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasContentDescription("Show Inbox in tab bar")).performClick()
    compose.onNode(hasContentDescription("Show Issues in tab bar")).performScrollTo().performClick()
    compose.onNode(hasContentDescription("Close tab editor")).performClick()
    compose.onNode(hasContentDescription("Inbox")).assertDoesNotExist()
    compose.onNode(hasContentDescription("Issues")).performClick()
    compose.onNode(hasText("Issues")).assertExists()
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  fun settingsOpensManagementPagesAndHiddenTabs() {
    showPairedShell()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    compose.onNode(hasContentDescription("Settings")).performClick()
    fun open(row: String, title: String = row) {
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(row))
      val target = compose.onNode(hasText(row)).performScrollTo()
      val rootBottom = compose.onRoot().getUnclippedBoundsInRoot().bottom
      if (target.getUnclippedBoundsInRoot().bottom > rootBottom - 104.dp) {
        compose.onNode(hasScrollToNodeAction()).performTouchInput { swipeUp(startY = bottom * 0.6f, endY = bottom * 0.25f) }
      }
      compose.onNode(hasText(row)).performClick()
      compose.onNode(hasText("Settings")).assertDoesNotExist()
      compose.onNode(hasText(title)).assertExists()
      back()
    }
    open("Sharing & access")
    open("Tools", "MCP servers")
    open("Providers")
    open("Projects")
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Source control & issues"))
    compose.onNode(hasText("Source control & issues")).performClick()
    open("Source control")
    open("Workflow runs", "Workflows")
    back()
    open("Scheduled tasks")
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Source control & issues"))
    compose.onNode(hasText("Source control & issues")).performClick()
    open("Issues")
    compose.onNode(hasContentDescription("Groups and actions")).assertExists()
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun threadDetailsOpensAndDismissesEachToolOnTheSameThread() {
    val ref = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-2"))
    showPairedShell(LaunchRequest(1, thread = ref))
    val details = hasContentDescription("Open thread details for Fix scroll jump")
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    fun open(row: String) {
      compose.onNode(details).performClick()
      if (row != "Git") compose.onNode(hasText("More actions")).performScrollTo().performClick()
      compose.waitUntil(WAIT_MS) { shows(row) }
      compose.onNode(hasText(row)).performScrollTo().performClick()
      compose.onNode(hasContentDescription("Close details")).assertDoesNotExist()
    }
    open("Hand off to another computer")
    compose.waitUntil(WAIT_MS) { shows("Move thread") }
    compose.onNode(hasContentDescription("Back")).performClick()
    open("Git")
    compose.onNode(hasContentDescription("Back")).performClick()
    open("Share with guest")
    compose.onNode(hasText("Guest access")).assertExists()
    compose.onNode(hasContentDescription("Close")).performClick()
    open("Thread group")
    compose.onNode(hasText("Create group")).assertExists()
    compose.onNode(hasContentDescription("Close")).performClick()
    compose.onNode(details).assertExists()
  }

  @Test
  fun firstFrameDoesNotWaitForAppearanceAndWindowFollowsMaterialYou() {
    val core = readyCore()
    core.pairNow(world)
    val activity = compose.activity
    activity.getSharedPreferences("appearance", 0).edit().putString("mode", "Dark").putString("palette", "MaterialYou").commit()
    val release = CountDownLatch(1)
    val context = object : ContextWrapper(activity) {
      override fun getApplicationContext() = this
      override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
        check(!Looper.getMainLooper().isCurrentThread) { "Synchronous preference access: $name" }
        if (name in setOf("appearance", "notifications", "tabs", "speech", "fast_widget")) {
          release.await()
        }
        return super.getSharedPreferences(name, mode)
      }
    }
    fun background() = (activity.window.decorView.background as ColorDrawable).color
    try {
      compose.setContent {
        CompositionLocalProvider(LocalContext provides context) {
          FastAppRoot(core, Pairings(core, scope), noShares(core), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1)), systemDark = false)
        }
      }
      compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
      compose.runOnIdle { assertEquals(FastSurface.Chats.canvas(false).toArgb(), background()) }
    } finally {
      release.countDown()
    }
    val resolved = DarkTheme.colors.withPalette(ThemePalette.MaterialYou, activity).screen.toArgb()
    compose.waitUntil(WAIT_MS) { background() == resolved }
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  fun secondaryReadsWaitForTheirTabAndConnectOpensFromBothEntryPoints() {
    val core = readyCore()
    core.pairNow(world)
    val pairings = Pairings(core, scope)
    val launches = MutableStateFlow(LaunchRequest(1))
    compose.setContent { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), launches) }
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    for (tab in listOf("Chats", "Inbox", "PRs", "Usage")) {
      compose.onNode(hasContentDescription(tab)).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    }
    val summary = "server.getUsageSummary"
    val pulls = "pullRequests.list"
    assertTrue(host.requests.none { it.tag in setOf(summary, pulls, "server.getConfig", "terminal.attach", "subscribeTerminalMetadata") })
    compose.onNode(hasContentDescription("Usage")).performClick().assertIsSelected()
    compose.waitUntil(WAIT_MS) { host.requestsFor("server.getConfig").isNotEmpty() }
    compose.onNode(hasText("Limits")).assertIsDisplayed().assertIsSelected()
    assertTrue(host.requestsFor(summary).isEmpty())
    compose.onNode(hasText("Cost")).performClick().assertIsSelected()
    compose.waitUntil(WAIT_MS) { compose.runOnIdle { host.requestsFor(summary).isNotEmpty() } }
    assertEquals("day", host.requestsFor(summary).single().payload.string("resolution"))
    assertTrue(host.requestsFor(pulls).isEmpty())
    compose.onNode(hasContentDescription("PRs")).performClick().assertIsSelected()
    compose.waitUntil(WAIT_MS) { host.requestsFor(pulls).isNotEmpty() }
    back()
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.onNode(hasText("T3 Account")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Sign in") }
    back()
    compose.onNode(hasText("Environments")).performClick()
    compose.onNode(hasText("Connect a computer")).performClick()
    compose.onNode(hasText("Sign in with T3 Connect")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Sign in") }
    back()
    back()
    back()
    back()
    compose.waitUntil(WAIT_MS) { shows("Fix scroll jump") }
    assertEquals(1, host.requestsFor(pulls).size)
    assertEquals(1, host.requestsFor(summary).size)
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun visibleThreadSuppressesItsAlertAndTerminalDetachesOnBack() {
    val streams = java.util.concurrent.ConcurrentLinkedQueue<HostStream>()
    host.onStream("subscribeTerminalMetadata") {}
    host.onStream("terminal.attach") { streams.add(it) }
    world.scopes += " terminal:read terminal:operate"
    val core = readyCore()
    core.pairNow(world)
    val observed = AndroidCore(core, LazyTransport())
    val ref = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-2"))
    val active = MutableStateFlow<ThreadRef?>(null)
    val launches = MutableStateFlow(LaunchRequest(1, thread = ref))
    val pairings = Pairings(observed, scope)
    compose.setContent { FastAppRoot(observed, pairings, noShares(observed), mutableIntStateOf(0), launches, activeThread = active) }
    compose.waitUntil(WAIT_MS) { active.value == ref && shows("Fix scroll jump") }
    val app = compose.activity.application
    shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    val alerts = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
      AttentionNotifier(app).observe(core, active, MutableStateFlow(NotificationMode.NeedsAttentionOnly))
    }
    world.askOne(ref.threadId.value, "here", "This thread?")
    world.askOne("thread-3", "away", "Another thread?")
    compose.waitUntil(WAIT_MS) { manager.activeNotifications.isNotEmpty() }
    assertEquals(1, manager.activeNotifications.size)
    assertTrue(manager.activeNotifications.single().tag.orEmpty().contains("thread-3"))
    alerts.cancel()
    compose.onNode(hasContentDescription("Open thread details for Fix scroll jump")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Terminal") }
    compose.onNode(hasText("Terminal")).performClick()
    compose.waitForIdle()
    assertEquals(null, active.value)
    compose.waitUntil(WAIT_MS) { streams.isNotEmpty() }
    back()
    compose.waitUntil(WAIT_MS) { active.value == ref }
    compose.waitUntil(WAIT_MS) { streams.none { it.open } }
    assertTrue(host.requestsFor("terminal.close").isEmpty())
    compose.onNode(hasContentDescription("Open thread details for Fix scroll jump")).assertExists()
    compose.onNode(hasContentDescription("Close details")).assertDoesNotExist()
    back()
    compose.waitUntil(WAIT_MS) { active.value == null && shows("Chats") }
  }

  @Test
  @Config(qualifiers = "w360dp-h420dp")
  fun homeScrollDefersWritesAndReturnsToIdle() {
    val core = readyCore()
    core.pairNow(world)
    val scrolling = mutableListOf<Boolean>()
    val observed = object : T3Core by core {
      override fun setScrollActive(active: Boolean) {
        scrolling.add(active)
        core.setScrollActive(active)
      }
    }
    val pairings = Pairings(observed, scope)
    val launches = MutableStateFlow(LaunchRequest(1))
    compose.setContent { FastAppRoot(observed, pairings, noShares(observed), mutableIntStateOf(0), launches) }
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
    compose.waitForIdle()
    assertTrue(scrolling.contains(true))
    assertEquals(false, scrolling.last())
  }

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun quickTapShowsReadyMessagesInTheNextFrame() = framesToMessages(tap = true)

  @Test
  fun pairedLinkShowsReadyMessagesInTheNextFrame() = framesToMessages(tap = false)

  @Test
  @Config(qualifiers = "w360dp-h800dp")
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun quickTapOnCachedThreadShowsNewestMessageOnFirstFrameWithoutLoading() {
    val dir = File(compose.activity.filesDir, "launch-cached").apply { deleteRecursively() }
    val vault = InMemoryVault()
    val seedScope = coreScope()
    val seededRef: ThreadRef
    val title: String
    val newestMessage: String
    try {
      val seed = T3Core(corePlatform(dir, vault, host, host, seedScope, { "test" }))
      seed.startInFront()
      seed.pairNow(world)
      runBlocking {
        withTimeout(WAIT_MS) {
          val row = seed.threads.first { it.rows.isNotEmpty() }.rows.first()
          seededRef = row.ref
          title = checkNotNull(row.title)
          val handle = seed.thread(seededRef)
          val model = handle.model.first { it.status == ThreadStatus.Current && it.rows.isNotEmpty() }
          newestMessage = model.rows.filterIsInstance<UserMessageRow>().last().text
          handle.presented(model)
          handle.close()
          seed.lifecycle(AppLifecycle.Background)
          val cacheFile = File(dir, "cache.db")
          while (!isStored(cacheFile, seededRef.threadId.value)) kotlinx.coroutines.delay(10)
        }
      }
    } finally {
      seedScope.cancel()
    }

    world.holdThreads()
    val core = T3Core(corePlatform(dir, vault, host, host, scope, { "test" }))
    core.startInFront()
    runBlocking { withTimeout(WAIT_MS) { core.threads.first { list -> list.rows.any { it.ref == seededRef } } } }
    val launches = MutableStateFlow(LaunchRequest(1))
    var openedHandle: ThreadHandle? = null
    val observed =
      object : T3Core by core {
        override fun thread(ref: ThreadRef) = core.thread(ref).also { openedHandle = it }
      }
    val pairings = Pairings(observed, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(observed, pairings, noShares(observed), mutableIntStateOf(0), launches) } }
    compose.waitUntil(WAIT_MS) { shows(title) }
    compose.mainClock.autoAdvance = false

    compose.onNode(hasText(title)).performTouchInput {
      down(center)
      advanceEventTime(10)
      up()
    }
    compose.waitForIdle()
    val opened = checkNotNull(openedHandle)
    runBlocking { withTimeout(WAIT_MS) { opened.model.first { it.rows.isNotEmpty() } } }
    compose.mainClock.advanceTimeByFrame()

    assertFalse("first frame must never show Loading messages", shows("Loading messages"))
    assertTrue("first frame must show the newest cached message", shows(newestMessage))
    assertEquals(ThreadStatus.Syncing, opened.model.value.status)
  }

  private fun isStored(file: File, threadId: String): Boolean {
    if (!file.exists()) return false
    return runCatching {
      android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT 1 FROM thread_meta WHERE thread = ? AND seq IS NOT NULL", arrayOf(threadId)).use { it.moveToFirst() }
      }
    }.getOrDefault(false)
  }

  private fun framesToMessages(tap: Boolean) {
    val core = readyCore()
    core.pairNow(world)
    val row = runBlocking { withTimeout(WAIT_MS) { core.threads.first { it.rows.isNotEmpty() }.rows.first() } }
    val launches = MutableStateFlow(LaunchRequest(1))
    var opened: ThreadHandle? = null
    val observed =
      object : T3Core by core {
        override fun thread(ref: ThreadRef) = core.thread(ref).also { opened = it }
      }
    val pairings = Pairings(observed, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(observed, pairings, noShares(observed), mutableIntStateOf(0), launches) } }
    compose.waitUntil(WAIT_MS) { shows(checkNotNull(row.title)) }
    compose.mainClock.autoAdvance = false
    if (tap) {
      compose.onNode(hasText(checkNotNull(row.title))).performTouchInput {
        down(center)
        advanceEventTime(1)
        up()
      }
    } else {
      compose.runOnIdle { launches.value = LaunchRequest(2, thread = row.ref) }
    }
    compose.waitForIdle()
    var frames = 0
    while (opened == null && frames < 3) {
      compose.mainClock.advanceTimeByFrame()
      frames++
    }
    val model = runBlocking { withTimeout(WAIT_MS) { checkNotNull(opened).model.first { it.status == ThreadStatus.Current } } }
    val prompt = model.rows.filterIsInstance<UserMessageRow>().last().text
    while (!shows(prompt) && frames < 4) {
      compose.mainClock.advanceTimeByFrame()
      frames++
    }
    val prompts = compose.onAllNodes(hasText(prompt))
    val firstBounds = prompts.fetchSemanticsNodes().map { it.boundsInRoot }
    assertEquals(false, firstBounds.isEmpty())
    compose.mainClock.advanceTimeByFrame()
    assertEquals(firstBounds, prompts.fetchSemanticsNodes().map { it.boundsInRoot })
    assertEquals(1, frames)
  }

  @Test
  fun aNewerPromptWinsEvenWhenTheOlderShareFinishesLater() {
    val core = readyCore()
    val shares = noShares(core)
    val launches = MutableStateFlow(LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://new?prompt=Newest")), 2))
    val pairings = Pairings(core, scope)
    compose.setContent { FastAppRoot(core, pairings, shares, mutableIntStateOf(0), launches) }
    compose.waitForIdle()
    shares.offer(dev.deepu.fast.app.newthread.Share("older", "Older share", emptyList(), seq = 1))
    compose.waitUntil(WAIT_MS) { core.unsent.value.any { it.draft == "older" } && shares.arrived.value == null }
    core.pairNow(world)
    compose.waitUntil(WAIT_MS) { shows("Newest") }
    compose.onNode(hasSetTextAction() and hasText("Newest")).assertExists()
    assertTrue(core.unsent.value.any { it.draft == "older" && it.line == "Older share" })
  }

  @Test
  fun aShareSupersedesAnUnpairedPromptWithoutInheritingItsText() {
    val core = readyCore()
    val launches = MutableStateFlow(LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://new?prompt=Old")), 1))
    val shares = noShares(core)
    val pairings = Pairings(core, scope)
    compose.setContent { FastAppRoot(core, pairings, shares, mutableIntStateOf(0), launches) }
    compose.waitForIdle()
    shares.offer(dev.deepu.fast.app.newthread.Share("shared", "New share", emptyList()))
    compose.waitUntil(WAIT_MS) { core.unsent.value.any { it.draft == "shared" } && shares.arrived.value == null }
    compose.waitForIdle()
    core.pairNow(world)
    compose.waitUntil(WAIT_MS) { shows("New share") }
    compose.onNode(hasText("Old")).assertDoesNotExist()
  }

  @Test
  fun aThreadAskedForBeforeItsHostIsPairedOpensWithItsTextOnceTheHostIs() {
    val core = readyCore()
    val launches = MutableStateFlow(LaunchRequest(1, fakeThreadId = THREAD, autoSend = "hello"))
    val pairings = Pairings(core, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), launches) } }
    compose.waitForIdle()

    core.pairNow(world)
    compose.waitUntil(WAIT_MS) { dispatched().isNotEmpty() }
    assertEquals(listOf(THREAD to "hello"), dispatched())
  }

  @Test
  fun aThreadAskedForBeforeItsHostIsPairedStillOpensAfterTheScreenIsRecreated() {
    val core = readyCore()
    val launches = MutableStateFlow(LaunchRequest(1, fakeThreadId = THREAD, autoSend = "hello"))
    val restore = StateRestorationTester(compose)
    val pairings = Pairings(core, scope)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), launches) } }
    compose.waitForIdle()

    launches.value = LaunchRequest(1)
    restore.emulateSavedInstanceStateRestore()
    core.pairNow(world)
    compose.waitUntil(WAIT_MS) { dispatched().isNotEmpty() }
    assertEquals(listOf(THREAD to "hello"), dispatched())
  }

  @Test
  fun aLinkToAThreadOnAHostThatIsNotPairedSaysSoAndKeepsSayingItAfterRecreation() {
    val core = readyCore()
    core.pairNow(world)
    val elsewhere = ThreadRef(EnvironmentId("env-elsewhere"), ThreadId("thread-elsewhere"))
    val restore = StateRestorationTester(compose)
    val pairings = Pairings(core, scope)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1, thread = elsewhere))) } }
    compose.waitUntil(WAIT_MS) { shows(HOST_NOT_PAIRED) }

    restore.emulateSavedInstanceStateRestore()
    compose.waitForIdle()
    assertEquals(true, shows(HOST_NOT_PAIRED))
  }

  @Test
  fun aFirstPairingThatFinishesWhileTheScreenIsRecreatedLandsOnHomeWithOneHost() {
    val exchange = CompletableDeferred<Unit>()
    val held = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) exchange.await()
      host.execute(request)
    }
    val core = readyCore(held)
    val restore = StateRestorationTester(compose)
    val pairings = Pairings(core, scope)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.onNode(hasContentDescription("Address")).performTextInput(world.pairingLink)
    compose.onNode(hasText("Pair")).performScrollTo().performClick()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }

    restore.emulateSavedInstanceStateRestore()
    exchange.complete(Unit)
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
    compose.waitUntil(WAIT_MS) { shows("Chats") }
    assertEquals(true, shows("Chats"))
    assertEquals(1, core.environments.value.size)
  }

  @Test
  fun aSecondPairingThatFinishesWhileTheScreenIsRecreatedReturnsHome() {
    var exchange: CompletableDeferred<Unit>? = null
    val held = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) exchange?.await()
      host.execute(request)
    }
    val core = readyCore(held)
    core.pairNow(world)
    val pairings = Pairings(core, scope)
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.onNode(hasContentDescription("Groups and actions")).performClick()
    compose.onNode(hasText("Pair a host")).performClick()
    exchange = CompletableDeferred()
    compose.onNode(hasContentDescription("Address")).performTextInput(world.pairingLink)
    compose.onNode(hasText("Pair")).performScrollTo().performClick()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }

    restore.emulateSavedInstanceStateRestore()
    exchange?.complete(Unit)
    compose.waitUntil(WAIT_MS) { shows("Chats") }
    assertFalse(shows("Connect a computer"))
  }

  @Test
  fun aPairingThatFailsWhileTheScreenIsRecreatedSaysWhy() {
    val exchange = CompletableDeferred<Unit>()
    val held = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) {
        exchange.await()
        throw java.io.IOException("exchange refused")
      }
      host.execute(request)
    }
    val core = readyCore(held)
    val pairings = Pairings(core, scope)
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, noShares(core), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.onNode(hasContentDescription("Address")).performTextInput(world.pairingLink)
    compose.onNode(hasText("Pair")).performScrollTo().performClick()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }

    restore.emulateSavedInstanceStateRestore()
    exchange.complete(Unit)
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasText("exchange refused", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    assertEquals(false, shows("Pairing…"))
  }

  private fun noShares(core: T3Core) = Shares(core, { null }, scope)

  private fun readyCore(http: HttpTransport = host): T3Core {
    val dir = File(compose.activity.filesDir, "launch").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, InMemoryVault(), host, http, scope, { "test" }))
    assertFalse("Core construction touched database storage before startup", dir.exists())
    core.startInFront()
    return core
  }

  private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

  private fun dispatched(): List<Pair<String?, String?>> =
    synchronized(world) { world.ledger.committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("threadId") to it.string("text") } }

  private companion object {
    const val THREAD = "thread-3"
    const val HOST_NOT_PAIRED = "Host not paired"
    const val WAIT_MS = 15_000L
  }
}
