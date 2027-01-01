package dev.deepu.fast.app.verification

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.home.ChatsHeader
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.search.HomeSearch
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FastMenu
import dev.deepu.fast.app.ui.FastMenuItem
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.app.ui.ScreenStack
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class Beta6MotionAndNavTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val rig = AppRig(compose)

  @Test fun firstLaunchCanRetryAnUnreadableConnectSelection() {
    val scope = coreScope()
    try {
      val core = T3Core(corePlatform(File(compose.activity.filesDir, "first-launch"), InMemoryVault(), rig.host, rig.host, scope, { "test" }))
      core.startInFront()
      val unavailable = object : T3Core by core {
        var first = true
        override val runtime: T3Core
          get() {
            if (!first) return core.runtime
            first = false
            throw android.database.sqlite.SQLiteException()
          }
      }
      rig.show(core = unavailable)
      rig.waitFor("Could not read saved connections")
      compose.onNodeWithText("Try again").performClick()
      rig.waitFor("Connect a computer")
    } finally {
      scope.cancel()
    }
  }

  @Test fun clearOpensTheDraftPageAndBackReturnsToTheThread() {
    val title = "Fix scroll jump"
    rig.pair(title)
    rig.show()
    rig.waitFor(title)
    compose.onNodeWithText(title).performClick()
    val field = compose.onNodeWithTag(TEXT_BOX)
    rig.waitFor { compose.onAllNodesWithTag(TEXT_BOX).fetchSemanticsNodes().isNotEmpty() }
    field.performTextInput("/clear")
    val clear = hasText("/clear") and !hasSetTextAction()
    rig.waitFor { compose.onAllNodes(clear).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(clear).performClick()
    rig.waitFor("What should we build")
    compose.onNode(hasSetTextAction()).assertIsFocused()
    compose.onNodeWithContentDescription("Back").performClick()
    field.assertIsDisplayed()
    compose.onNodeWithContentDescription("Open thread details for $title").assertExists()
  }

  @Test fun legacyDraftsKeepBothIdsAndSaveWithoutThePresentationFlag() {
    val page = Route.NewThread("route-2", "saved/draft:1")
    val fields = listOf("new-thread", page.id, page.draft)
    assertEquals(fields, Route.encode(page))
    assertEquals(page, Route.decode(fields))
    assertEquals(page, Route.decode(fields + "true"))
    assertEquals(page, Route.decode(fields + "false"))
    assertNull(Route.decode(fields + "unknown"))
    assertNull(Route.decode(fields.dropLast(1)))
  }

  @Test fun firstDraftFrameAlreadyHasTheEditorAndProject() {
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    compose.mainClock.autoAdvance = false
    compose.onNodeWithContentDescription("New thread").performClick()
    compose.waitForIdle()
    compose.mainClock.advanceTimeByFrame()
    compose.onNodeWithContentDescription("Choose project").assertExists()
    compose.onNode(hasSetTextAction()).assertIsFocused()
  }

  @Test fun coldDraftPushStartsAtTheTrailingEdgeAndMovesBothPagesTogether() {
    val home = Route.Home("home")
    val draft = Route.NewThread("new", "draft")
    val routes = mutableStateOf<List<Route>>(listOf(home))
    val pages = mutableMapOf<String, LayoutCoordinates>()
    compose.setContent {
      FastThemeProvider {
        ScreenStack(routes.value, {}, showHome = true) { route, _ ->
          Box(Modifier.fillMaxSize().onGloballyPositioned { pages[route.id] = it })
        }
      }
    }
    compose.waitForIdle()
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { Snapshot.withMutableSnapshot { routes.value = listOf(home, draft) } }
    compose.mainClock.advanceTimeByFrame()
    fun offset(id: String) = compose.runOnIdle {
      val page = pages.getValue(id)
      page.positionInRoot().x / page.size.width
    }
    assertEquals(1f, offset(draft.id), .001f)
    compose.mainClock.advanceTimeBy(96)
    val incoming = offset(draft.id)
    assertTrue(incoming > 0f && incoming < 1f)
    assertEquals(-.22f * (1f - incoming), offset(home.id), .002f)
    compose.mainClock.advanceTimeBy(176)
    assertEquals(0f, offset(draft.id), .001f)
  }

  @Test fun predictiveBackCanCancelThenCommitTheSameDraft() {
    val home = Route.Home("home")
    val draft = Route.NewThread("new", "draft")
    val routes = mutableStateOf<List<Route>>(listOf(home, draft))
    lateinit var page: LayoutCoordinates
    compose.setContent {
      FastThemeProvider {
        ScreenStack(routes.value, { routes.value = listOf(home) }, showHome = true) { route, _ ->
          if (route == draft) Box(Modifier.fillMaxSize().onGloballyPositioned { page = it })
        }
      }
    }
    val dispatcher = compose.activity.onBackPressedDispatcher
    fun drag() {
      compose.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT)) }
      compose.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT)) }
      compose.runOnIdle { assertEquals(.4f, page.positionInRoot().x / page.size.width, .002f) }
    }
    drag()
    compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
    compose.runOnIdle {
      assertEquals(draft, routes.value.last())
      assertEquals(0f, page.positionInRoot().x, .01f)
    }
    drag()
    compose.runOnIdle { dispatcher.onBackPressed() }
    compose.runOnIdle {
      assertEquals(listOf(home), routes.value)
      assertFalse(page.isAttached)
    }
  }

  @Test fun searchRevealKeepsTheFieldAtItsFinalWidthUntilClosed() {
    val search = HomeSearch().apply { open = true }
    val progress = mutableFloatStateOf(1f)
    compose.setContent {
      FastThemeProvider { ChatsHeader(false, null, search, true, {}, progress = progress) }
    }
    val field = compose.onNodeWithContentDescription("Search chats")
    val width = field.fetchSemanticsNode().layoutInfo.coordinates.size.width
    compose.runOnIdle { search.close() }
    for (fraction in listOf(.8f, .5f, .1f)) {
      compose.runOnIdle { progress.floatValue = fraction }
      assertEquals(width, field.fetchSemanticsNode().layoutInfo.coordinates.size.width)
    }
    compose.runOnIdle { progress.floatValue = 0f }
    compose.onNode(hasSetTextAction()).assertDoesNotExist()
    compose.onNodeWithContentDescription("Filter chats").assertExists()
  }

  @Test fun menuStartsAtItsAnchorAndSurvivesAnInterruptedExit() {
    val expanded = mutableStateOf(true)
    var mounts = 0
    var disposals = 0
    val positions = mutableListOf<Float>()
    compose.setContent {
      FastThemeProvider {
        FastSheetHost {
          Box(Modifier.offset(40.dp, 120.dp).size(48.dp)) {
            FastMenu(expanded.value, {}, Modifier.onGloballyPositioned { positions.add(it.positionInRoot().y) }) {
              DisposableEffect(Unit) {
                mounts++
                onDispose { disposals++ }
              }
              FastMenuItem("Choice") {}
            }
          }
        }
      }
    }
    compose.waitForIdle()
    assertTrue(positions.isNotEmpty())
    assertTrue(positions.all { it >= with(compose.density) { 168.dp.toPx() } - 1f })
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { Snapshot.withMutableSnapshot { expanded.value = false } }
    compose.mainClock.advanceTimeBy(80)
    compose.runOnIdle {
      assertEquals(0, disposals)
      Snapshot.withMutableSnapshot { expanded.value = true }
    }
    compose.mainClock.advanceTimeBy(256)
    compose.runOnIdle {
      assertEquals(1, mounts)
      Snapshot.withMutableSnapshot { expanded.value = false }
    }
    compose.mainClock.advanceTimeBy(256)
    compose.runOnIdle { assertEquals(1, disposals) }
  }
}
