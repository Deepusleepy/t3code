package dev.deepu.fast.app.home

import dev.deepu.fast.app.theme.DevicePreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.*
import dev.deepu.fast.app.dock.dockDestinations
import dev.deepu.fast.app.dock.scrollTabToTop
import dev.deepu.fast.app.dock.tabContent
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FloatingDock
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.CompositionCounts
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.present.HomeOptions
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class PairedProjects {
  private val scope = coreScope()
  private val socket = fakeSocketThread()
  val local = FakeHost(socket)
  val remote = FakeHost(socket)
  val desk = FakeWorld(local, socket, longRows = 8).apply { label = "Desk" }
  val away = FakeWorld(remote, socket, environment = "away", origin = "http://away.t3.local", longRows = 8).apply { label = "Away" }

  fun close() {
    scope.cancel()
    socket.cancel()
  }

  fun start(dir: File, groups: Boolean = false, moved: Boolean = false, groupName: String = "Release"): T3Core {
    fun host(url: String) = if ("away.t3.local" in url) remote else local
    val sockets = WireSocketFactory { url, headers, listener ->
      val host = host(url)
      host.open(url, headers, object : WireListener by listener {
        override fun onMessage(text: String) {
          var frame = text
          for (project in listOf("app", "site")) {
            if (host == local && project == "site") continue
            val folder = if (host == local || project == "site") "ui" else "api"
            frame = frame.replace(
              """"workspaceRoot":"/work/project-$project"""",
              """"workspaceRoot":"/repo/$folder","repositoryIdentity":{"rootPath":"/repo","origin":{"canonicalKey":"example/repo","name":"Shared"}}""",
            )
          }
          if (moved && host == remote) {
            frame = frame.replace(
              """"id":"thread-3","projectId"""",
              """"id":"thread-3","movedFrom":{"environmentId":"${desk.environment}","threadId":"thread-2"},"projectId"""",
            )
          }
          if (groups) {
            for ((id, name) in mapOf(1 to "In progress", 2 to groupName, 3 to groupName, 4 to "Past work", 5 to "Later")) {
              frame = frame.replace(""""id":"thread-$id","projectId"""", """"id":"thread-$id","group":{"id":"group-$name","name":"$name"},"projectId"""")
            }
          }
          listener.onMessage(frame)
        }
      })
    }
    val http = HttpTransport { host(it.url).execute(it) }
    val core = T3Core(corePlatform(File(dir, "paired"), InMemoryVault(), sockets, http, scope, { "test" }))
    core.startInFront()
    core.pairNow(desk)
    if (!groups) core.pairNow(away)
    return core
  }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h1320dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeGroupingTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)
  private val hosts = PairedProjects()

  @After fun close() = hosts.close()

  @Test fun workingEndsBeforeTheUngroupedCard() = checkActiveCard(ThreadListSection.Working)

  @Test fun pinnedEndsBeforeTheUngroupedCard() = checkActiveCard(ThreadListSection.Pinned)

  private fun checkActiveCard(section: ThreadListSection) {
    val ref = app.pair("Fix scroll jump")
    if (section == ThreadListSection.Working) app.world.work(ref.threadId.value)
    else app.world.elsewhere(ref.threadId.value, "thread.pin", "orderKey" to "a")
    app.waitForCore { app.core.threads.value.rowOf(ref)?.section == section }
    val items = homeItems(app.core.threads.value, setOf("Working"), SETTLED_FIRST_PAGE)
    val rows = items.filterIsInstance<HomeItem.Thread>()
    assertEquals(ref, rows.first().row.ref)
    assertFalse(rows[0].sharesCard(rows[1]))
    assertFalse(rows[1].sharesCard(rows[0]))
    assertTrue(rows[1].sharesCard(rows[2]))
    assertFalse(items.any { it is HomeItem.Divider && it.label == "Recent" })
    app.show(dark = true)
    app.waitFor(rows[2].row.displayTitle())
    compose.onNodeWithText(section.name).assertIsDisplayed()
    compose.onNodeWithText("Recent").assertDoesNotExist()
    fun bounds(index: Int) = compose.onNodeWithText(rows[index].row.displayTitle()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    val density = compose.density.density
    assertEquals(14f, (bounds(1).top - bounds(0).bottom) / density, 0.5f)
    assertEquals(0f, (bounds(2).top - bounds(1).bottom) / density, 0.5f)
    compose.onNodeWithContentDescription("Groups and actions").performClick()
    compose.onNodeWithText("Arrange threads").performClick()
    compose.onNodeWithText("Active").assertIsDisplayed()
    compose.onNodeWithContentDescription("Move Fix scroll jump down").assertIsNotEnabled()
  }

  @Test
  fun cachedChatsRenderImmediatelyAndHiddenComputersAreFilteredBeforeInboxCountsAppear() {
    val ref = app.pair("Fix scroll jump")
    app.world.askOne(ref.threadId.value, "choice", "Choose a branch")
    app.waitForCore { app.core.threads.value.badge == 1 }
    val context = compose.activity.applicationContext
    val store = context.getSharedPreferences("home", 0)
    store.edit().putString("hidden", """["${ref.environmentId.value}"]""").apply()
    val prefs = HomePrefs()
    val load = CompletableDeferred<Unit>()
    compose.setContent {
      LaunchedEffect(prefs) { load.await(); prefs.observe(context) }
      FastThemeProvider {
        HomeScreen(
          app.core, true, remember { WarmHandles(app.core) }, rememberLazyListState(),
          onOpen = {}, tab = RootTab.Chats, onTab = {}, onSearchHit = { _, _ -> },
          onOpenUnsupported = {}, onPair = {}, onOpenArchived = {},
          unsent = remember { UnsentThreads(app.core, {}, {}) }, onTryShareAgain = null,
          onNewThread = {}, onSettings = {}, prefs = prefs,
        )
      }
    }
    assertFalse(prefs.loaded)
    compose.onNodeWithContentDescription("New thread").assertIsDisplayed()
    compose.onNodeWithText("Fix scroll jump").assertIsDisplayed()
    compose.onNodeWithText("Loading chats…").assertDoesNotExist()
    compose.onNodeWithContentDescription("Inbox, 1 waiting").assertDoesNotExist()
    load.complete(Unit)
    app.waitFor("All computers are hidden")
    compose.onNodeWithText("Fix scroll jump").assertDoesNotExist()
    compose.onNodeWithContentDescription("Inbox, 1 waiting").assertDoesNotExist()
    compose.runOnUiThread { store.edit().remove("hidden").apply() }
    app.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("Inbox, 1 waiting").assertExists()
  }

  @Test
  @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
  fun narrowDockAndSearchKeepSeparateTouchTargets() {
    app.pair()
    app.show(dark = true)
    app.waitFor("Fix scroll jump")
    fun checkTargets(vararg labels: String) {
      val bounds = labels.map { label ->
        val node = compose.onNodeWithContentDescription(label)
        node.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        node.fetchSemanticsNode().boundsInRoot
      }
      bounds.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left) }
    }
    checkTargets("Groups and actions", "Filter chats", "Search chats")
    checkTargets("Inbox", "Chats", "PRs", "Usage", "Settings", "New thread")
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("fix")
    checkTargets("Clear search", "Close search")
    compose.onNodeWithContentDescription("Chats").assertDoesNotExist()
    compose.onNodeWithContentDescription("Close search").performClick()
    compose.onNodeWithContentDescription("Chats").assertIsSelected()
  }

  @Test
  fun retappingAnEmptySecondaryTabKeepsItSelected() {
    compose.setContent {
      FastThemeProvider {
        val view = LocalView.current
        val scope = rememberCoroutineScope()
        Column {
          LazyColumn(Modifier.tabContent().weight(1f)) {}
          FloatingDock(TabLayout.Default, RootTab.Pulls, true, 0, {}, {}, {}) { scope.launch { view.scrollTabToTop() } }
        }
      }
    }
    compose.onNode(hasScrollToIndexAction()).assertExists()
    repeat(2) { compose.onNodeWithContentDescription("PRs").performClick() }
    compose.onNodeWithContentDescription("PRs").assertIsSelected()
  }

  @Test
  fun hiddenInboxLeavesRoomForIssuesAndFixedSettings() {
    val layout = TabLayout.Default.setVisible(TabDestination.Inbox, false).setVisible(TabDestination.Issues, true)
    for (tab in RootTab.entries) {
      val dock = dockDestinations(layout, tab)
      assertEquals(5, dock.size)
      if (tab != RootTab.Schedules) assertTrue(TabDestination.Issues in dock)
      assertEquals(TabDestination.Settings, dock.last())
      assertTrue(TabDestination.Chats in dock)
      assertFalse(TabDestination.Inbox in dock)
      if (tab != RootTab.Inbox) assertTrue(dock.any { it.id == tab.key })
    }
  }

  @Test
  fun settingsOpensHiddenInboxWithoutRestoringItsDockCircle() {
    compose.activity.getSharedPreferences("tabs", 0).edit().putString("layout",
      """{"order":["home","inbox","pulls","usage","settings","issues"],"hidden":["inbox"]}""").apply()
    app.pair()
    app.show()
    app.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Inbox"))
    compose.onNodeWithText("Inbox").performClick()
    app.waitFor("Finished")
    compose.onNodeWithContentDescription("Inbox").assertDoesNotExist()
    compose.onNodeWithContentDescription("Chats").assertIsNotSelected().performClick()
    app.waitFor("Chats")
  }

  @Test
  fun aMinimalSavedLayoutHidesInboxAndKeepsTheOpenedDestinationSelected() {
    compose.activity.getSharedPreferences("tabs", 0).edit().putString("layout",
      """{"order":["home","inbox","pulls","usage","settings"],"hidden":["inbox","pulls","usage"]}""").apply()
    app.pair()
    app.show()
    app.waitFor { compose.onAllNodesWithContentDescription("More").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithContentDescription("Inbox").assertDoesNotExist()
    compose.onNodeWithContentDescription("Chats").assertIsSelected()
    compose.onNodeWithContentDescription("Settings").assertExists()
    compose.onNodeWithContentDescription("More").performClick()
    compose.onNodeWithText("Usage").performClick()
    compose.onNodeWithContentDescription("Usage").assertIsSelected()
    compose.onNodeWithContentDescription("Chats").performClick()
    compose.onNodeWithContentDescription("More").assertExists()
    compose.onNodeWithContentDescription("Inbox").assertDoesNotExist()
  }

  @Test
  fun hidingInboxGivesItsSpaceToTheTabsAndKeepsTheRequest() {
    val ref = app.pair()
    app.world.askOne(ref.threadId.value, "choice", "Choose a branch")
    app.waitForCore { app.core.threads.value.badge == 1 }
    app.show()
    val inbox = hasContentDescription("Inbox, 1 waiting")
    fun chats() = compose.onNodeWithContentDescription("Chats").fetchSemanticsNode().boundsInRoot
    app.waitFor { compose.onAllNodes(inbox).fetchSemanticsNodes().isNotEmpty() }
    val before = chats()
    val prefs = DevicePreferences.get(compose.activity).appearance
    prefs.updateLabs { it.copy(inboxEnabled = false) }
    app.waitFor { compose.onAllNodes(inbox).fetchSemanticsNodes().isEmpty() && chats().width > before.width }
    compose.onNode(hasContentDescription("Inbox", substring = true)).assertDoesNotExist()
    assertTrue(chats().left < before.left)
    prefs.updateLabs { it.copy(inboxEnabled = true) }
    app.waitFor { compose.onAllNodes(inbox).fetchSemanticsNodes().size == 1 }
    assertEquals(before, chats())
    compose.onNode(inbox).performClick()
    app.waitFor("Waiting on you")
    compose.onNodeWithContentDescription("Chats").assertIsNotSelected()
    compose.runOnUiThread { prefs.updateLabs { it.copy(inboxEnabled = false) } }
    app.waitFor { compose.onAllNodes(inbox).fetchSemanticsNodes().isEmpty() }
    compose.onNodeWithText("Waiting on you").assertDoesNotExist()
    compose.onNodeWithContentDescription("Chats").assertIsSelected()
    compose.onNodeWithText("Recent").assertDoesNotExist()
    compose.onNodeWithText("Needs you").assertDoesNotExist()
    assertEquals(1, app.core.threads.value.badge)
  }

  @Test
  fun aProjectHidesUnscopedDraftsAndSwitchingToAnUnrelatedComputerClearsIt() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    for (host in core.environments.value) {
      core.newThread().apply {
        pickHost(host.id)
        edit("Draft on ${host.label}")
        leave()
      }
    }
    app.waitForCore { core.unsent.value.size == 2 }
    app.show(core = core)
    app.waitFor("Draft on Desk")
    fun selectProject() {
      compose.onNodeWithContentDescription("Filter chats").performClick()
      compose.onNode(hasText("Marketing site · Desk") and hasAnyAncestor(isDialog())).performClick()
    }
    selectProject()
    compose.onNodeWithText("Not started").assertDoesNotExist()
    compose.onNodeWithContentDescription("Remove Marketing site filter").performClick()
    app.waitFor("Draft on Desk")
    app.waitFor("Draft on Away")
    selectProject()
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNode(hasText("Away") and hasAnyAncestor(isDialog())).performClick()
    compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
    app.waitFor("Draft on Away")
    compose.onNodeWithContentDescription("Remove Unavailable project filter").assertDoesNotExist()
    compose.onNodeWithContentDescription("Remove Away filter").performClick()
    app.waitFor("Draft on Desk")
    compose.onNodeWithContentDescription("Remove Marketing site filter").assertDoesNotExist()
    selectProject()
    val desk = core.environments.value.single { it.label == "Desk" }.id
    val store = compose.activity.getSharedPreferences("home", 0)
    compose.runOnUiThread { store.edit().putString("hidden", """["${desk.value}"]""").apply() }
    app.waitFor("Draft on Away")
    compose.onNodeWithText("Draft on Desk").assertDoesNotExist()
    compose.runOnUiThread { store.edit().remove("hidden").apply() }
    app.waitFor("Draft on Desk")
    compose.onNodeWithContentDescription("Remove Marketing site filter").assertDoesNotExist()
  }

  @Test
  fun corruptFolderSettingsDoNotExposeAHiddenComputer() {
    val host = app.pair().environmentId
    compose.activity.getSharedPreferences("home", 0).edit()
      .putString("hidden", """["${host.value}"]""").putString("collapsed", "[")
      .putInt("groups", 1).putString("folders", "invalid").apply()
    app.show()
    app.waitFor("All computers are hidden")
    compose.onNodeWithContentDescription("New thread").assertExists()
    compose.onNodeWithText("Fix scroll jump").assertDoesNotExist()
  }

  @Test
  fun switchingDirectlyBetweenComputersKeepsTheSharedRepositoryAndScopesSearch() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    app.show(core = core)
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNodeWithText("Shared · 2 computers").performClick()
    compose.onNodeWithContentDescription("Filter chats").performClick()
    for ((computer, project) in listOf("Away" to "Shared", "Desk" to "Android app")) {
      compose.onNode(hasText(computer) and hasAnyAncestor(isDialog())).performClick()
      compose.onNode(hasText(project) and hasAnyAncestor(isDialog())).assertIsSelected()
    }
    compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
    compose.onNodeWithContentDescription("Remove Desk filter").assertExists()
    compose.onNodeWithContentDescription("Remove Android app filter").assertExists()
    compose.onNodeWithText("Approval card layout").assertExists()
    compose.onNodeWithText("Fix scroll jump").assertDoesNotExist()
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("approval")
    val rpc = "orchestration.searchThreads"
    app.waitFor { hosts.local.requestsFor(rpc).isNotEmpty() }
    assertEquals("""["project-app"]""", hosts.local.requestsFor(rpc).single().payload["projectIds"].toString())
    assertTrue(hosts.remote.requestsFor(rpc).isEmpty())
  }

  @Test
  fun repositoryFiltersAcrossComputersAndThePreviewSurvivesCollapse() {
    val core = hosts.start(compose.activity.filesDir)
    app.waitForCore { core.threads.value.rows.size == 12 }
    app.show(core = core, dark = true)
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNodeWithText("Folders").performClick()
    compose.onNodeWithText("Folders").assertIsSelected()
    compose.onNodeWithText("Shared · 2 computers").performClick()
    app.waitFor("Show more")
    compose.onNodeWithText("9").assertExists()
    compose.onNodeWithText("Show more").performClick()
    compose.onAllNodesWithText("Approval card layout").assertCountEquals(2)
    compose.onNodeWithText("Fix scroll jump").performClick()
    app.waitFor { compose.onAllNodesWithContentDescription("Open thread details for Fix scroll jump").fetchSemanticsNodes().isNotEmpty() }
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    app.waitFor("Show less")
    compose.onNode(hasText("Shared") and hasText("9")).performClick()
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    compose.onNodeWithText("Show less").assertDoesNotExist()
    compose.onNodeWithText("Approval card layout").assertDoesNotExist()
    compose.onNode(hasText("Shared") and hasText("9")).performClick()
    compose.onNodeWithText("Show less").performClick()
    app.waitFor("Show more")
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("scroll fix")
    app.waitFor("Fix scroll jump")
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    val rpc = "orchestration.searchThreads"
    app.waitFor { hosts.local.requestsFor(rpc).isNotEmpty() && hosts.remote.requestsFor(rpc).isNotEmpty() }
    assertEquals("""["project-app"]""", hosts.local.requestsFor(rpc).single().payload["projectIds"].toString())
    val ids = hosts.remote.requestsFor(rpc).single().payload["projectIds"].toString()
    assertTrue(ids, "project-app" in ids && "project-site" in ids)
  }

  @Test
  fun waitingPinStaysVisibleAndParkedGroupsExpandIndependently() {
    hosts.desk.elsewhere("thread-2", "thread.pin", "orderKey" to "n")
    hosts.desk.ask("thread-2", listOf("ask" to "Proceed?"))
    hosts.desk.elsewhere("thread-4", "thread.settle")
    hosts.desk.elsewhere("thread-5", "thread.snooze", "snoozedUntil" to "2099-01-01T00:00:00.000Z")
    val core = hosts.start(compose.activity.filesDir, groups = true)
    app.show(core = core)
    app.waitFor("Release")
    compose.onNodeWithText("Needs you").assertDoesNotExist()
    for (title in listOf("Pinned", "In progress")) compose.onNodeWithText(title).assertExists()
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    compose.onNodeWithText("Release").performClick()
    compose.onNodeWithText("Retry failed sends").assertDoesNotExist()
    compose.onNodeWithText("Fix scroll jump").assertDoesNotExist()
    compose.onNodeWithText("Release").performClick()
    compose.onAllNodesWithText("Fix scroll jump").assertCountEquals(1)
    compose.onNodeWithText("Retry failed sends").assertExists()
    for ((shelf, group, title) in listOf(Triple("Snoozed", "Later", "Approval card layout"), Triple("Settled", "Past work", "Keep drafts"))) {
      compose.onNodeWithText(shelf).performClick()
      compose.onNodeWithText(title).assertDoesNotExist()
      compose.onNodeWithText(group).performClick()
      compose.onNodeWithText(title).assertExists()
    }
    compose.onNodeWithText("Approval card layout").assertIsDisplayed()
    compose.onNodeWithText("Snoozed").performClick()
    compose.onNodeWithText("Approval card layout").assertDoesNotExist()
    compose.onNodeWithText("Keep drafts").assertIsDisplayed()
  }

  @Test
  fun openingThePickerKeepsStableRowsAndLayout() {
    app.pair()
    val shown = ShownThreads(app.core.threads)
    val catalog = HomeCatalog(emptyList(), emptyMap(), emptyMap())
    val options = HomeOptions(folderSendTimes = shown.model.rows.associate { it.ref to it.updatedAtEpochMs })
    val layout = shown.organize(catalog, options)
    assertSame(layout, shown.organize(catalog, options.copy()))
    val counts = CompositionCounts()
    app.show(counts)
    app.waitFor("Fix scroll jump")
    compose.waitForIdle()
    val rows = counts["ThreadRow"]
    assertTrue(rows > 0)
    compose.onNodeWithContentDescription("Filter chats").performClick()
    compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
    compose.waitForIdle()
    assertEquals(rows, counts["ThreadRow"])
  }
}
