package dev.deepu.fast.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.RootTab
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.LightTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoundationKitTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun stableProjectHuesMatchAcrossDevicesAndNormalizedNames() {
    assertEquals(projectMonogramColor("  Ａlpha "), projectMonogramColor("alpha"))
    assertEquals(projectMonogramColor("project"), projectMonogramColor("  "))
    assertNotEquals(projectMonogramColor("alpha"), projectMonogramColor("beta"))
    assertEquals(Color(0xFF3B82F6), projectMonogramColor("e"))
  }

  @Test
  fun everyLightMonogramContrastsWithItsTintedBackground() {
    val hues = ('a'..'r').map { projectMonogramColor(it.toString()) }.toSet()
    assertEquals(18, hues.size)
    for (hue in hues) {
      val ink = projectMonogramInk(hue, dark = false)
      val tint = hue.copy(alpha = 0.15f).compositeOver(LightTheme.colors.groupedCard)
      val contrast = (tint.luminance() + 0.05f) / (ink.luminance() + 0.05f)
      assertTrue("Hue $hue contrast $contrast", contrast >= 4.5f)
    }
  }

  @Test
  fun toggleReflectsTheControlledValueAndStopsWhenDisabled() {
    val checked = mutableStateOf(false)
    compose.setContent {
      FastThemeProvider {
        FastSwitch(checked.value, { checked.value = it }, Modifier.testTag("toggle"), enabled = !checked.value)
      }
    }
    val toggle = compose.onNodeWithTag("toggle")
    toggle.assertIsOff().performClick().assertIsOn()
    toggle.performClick().assertIsOn()
  }

  @Test
  fun closedPagesDiscardStateOnlyAfterLeavingComposition() {
    val home = Route.Home("home")
    val routes = mutableStateOf<List<Route>>(listOf(home))
    val mounted = mutableSetOf<String>()
    val discarded = mutableListOf<String>()
    compose.setContent {
      ScreenStack(routes.value, {}, showHome = true, onDiscard = { id ->
        assertFalse(id in mounted)
        discarded.add(id)
      }) { route, _ ->
        DisposableEffect(route.id) {
          mounted.add(route.id)
          onDispose { mounted.remove(route.id) }
        }
      }
    }
    compose.runOnIdle { routes.value = listOf(home, Route.Archived("archive")) }
    compose.runOnIdle { routes.value = routes.value + Route.Licenses("licenses") }
    compose.runOnIdle {
      assertTrue(discarded.isEmpty())
      routes.value = listOf(home)
    }
    compose.runOnIdle {
      assertEquals(listOf("archive", "licenses"), discarded)
      assertEquals(setOf("home"), mounted)
    }
  }

  @Test
  fun primaryTabsRetainOnlyTheMostRecentThreeAndPauseHiddenPages() {
    val tab = mutableStateOf(RootTab.Chats)
    val owners = mutableMapOf<RootTab, Lifecycle>()
    compose.setContent {
      TabTransition(tab.value, RootTab.entries.map { it.key }) { page ->
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(page) {
          owners[page] = lifecycle
          onDispose { owners.remove(page) }
        }
      }
    }
    val chats = compose.runOnIdle { owners.getValue(RootTab.Chats) }
    for (next in listOf(RootTab.Pulls, RootTab.Usage, RootTab.Chats, RootTab.Settings)) {
      compose.runOnIdle { tab.value = next }
    }
    compose.runOnIdle {
      assertEquals(setOf(RootTab.Usage, RootTab.Chats, RootTab.Settings), owners.keys)
      assertTrue(chats === owners[RootTab.Chats])
      assertEquals(Lifecycle.State.CREATED, chats.currentState)
      assertEquals(Lifecycle.State.RESUMED, owners.getValue(RootTab.Settings).currentState)
    }
  }

  private var dismissals = 0

  private fun showSheet() {
    val visible = mutableStateOf(true)
    compose.setContent {
      FastThemeProvider {
        FastSheet(visible.value, {
          dismissals++
          visible.value = false
        }) {
          Box(Modifier.fillMaxWidth().height(240.dp).testTag("content"))
        }
      }
    }
    compose.waitForIdle()
  }

  @Test
  fun draggingDownDismissesTheSheetOnceAndRemovesTheDialog() {
    showSheet()
    compose.onNodeWithTag("content").performTouchInput { swipeDown() }
    compose.onNodeWithTag("content").assertDoesNotExist()
    assertEquals(1, dismissals)
  }

  @Test
  fun cancellingPastThresholdReturnsTheSheetToItsOpenPosition() {
    showSheet()
    val body = compose.onNodeWithTag("content")
    val initial = body.fetchSemanticsNode().boundsInWindow
    body.performTouchInput {
      down(topCenter)
      moveBy(Offset(0f, height * 0.15f))
      moveBy(Offset(0f, height * 0.5f))
    }
    assertTrue(body.fetchSemanticsNode().boundsInWindow.top > initial.top + initial.height * 0.4f)
    body.performTouchInput { cancel() }
    assertEquals(0, dismissals)
    assertEquals(initial, body.assertIsDisplayed().fetchSemanticsNode().boundsInWindow)
    body.performTouchInput {
      down(topCenter)
      moveBy(Offset(0f, height * 0.5f))
      cancel()
    }
    assertEquals(initial, body.assertIsDisplayed().fetchSemanticsNode().boundsInWindow)
  }

  @Test
  fun backDuringExitDoesNotDismissTwice() {
    showSheet()
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    val body = compose.onNodeWithTag("content")
    val top = body.fetchSemanticsNode().boundsInWindow.top
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    assertEquals(1, dismissals)
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(80)
    assertTrue(body.fetchSemanticsNode().boundsInWindow.top > top)
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.mainClock.autoAdvance = true
    compose.onNodeWithTag("content").assertDoesNotExist()
    assertEquals(1, dismissals)
  }

  @Test
  fun blankSheetSpaceAndBackdropStayStillAndOnlyTheBackdropDismisses() {
    compose.setContent {
      FastThemeProvider {
        FastSheetHost {
          Sheet({ dismissals++ }) {
            Box(Modifier.fillMaxWidth().height(100.dp).background(Color.Red).testTag("body"))
          }
        }
      }
    }
    val root = compose.onRoot()
    val body = compose.onNodeWithTag("body", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    fun pixels() = compose.runOnIdle {
      val window = compose.activity.window.decorView
      Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888).also { window.draw(Canvas(it)) }
    }
    val initial = pixels()
    root.performTouchInput { down(Offset(body.center.x, body.top - 4f)) }
    compose.mainClock.advanceTimeBy(160)
    assertTrue(initial.sameAs(pixels()))
    root.performTouchInput { up() }
    assertEquals(0, dismissals)
    root.performTouchInput { down(center) }
    compose.mainClock.advanceTimeBy(160)
    assertTrue(initial.sameAs(pixels()))
    root.performTouchInput { up() }
    compose.onNodeWithTag("body").assertDoesNotExist()
    assertEquals(1, dismissals)
  }

  @Test
  fun popupOffersTheCurrentSelectionAndAcceptsAnother() {
    val expanded = mutableStateOf(true)
    compose.setContent {
      FastThemeProvider {
        Box {
          FastMenu(expanded.value, { expanded.value = false }) {
            FastMenuItem("System", selected = true) {}
            FastMenuItem("Dark") { expanded.value = false }
          }
        }
      }
    }
    compose.onNodeWithText("System").assertIsSelected()
    compose.onNodeWithText("Dark").performClick().assertDoesNotExist()
  }

  @Test
  fun workingTextStaysStillAtScaleZeroAndResumesWithMotion() {
    val resolver = compose.activity.contentResolver
    val key = Settings.Global.ANIMATOR_DURATION_SCALE
    val original = Settings.Global.getString(resolver, key)
    try {
      Settings.Global.putFloat(resolver, key, 0f)
      compose.setContent {
        FastThemeProvider(font = FontChoice.System) {
          ShimmerText("Checking changes", Fast.type.body, Modifier.background(Color.White))
        }
      }
      compose.runOnIdle { compose.activity.window.decorView.dispatchWindowFocusChanged(true) }
      val bounds = compose.onNodeWithText("Checking changes").fetchSemanticsNode().boundsInWindow
      fun pixels() = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val image = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.translate(-bounds.left, -bounds.top)
        view.draw(canvas)
        image
      }
      val still = pixels()
      compose.mainClock.advanceTimeBy(560)
      assertTrue(still.sameAs(pixels()))
      compose.runOnIdle {
        Settings.Global.putFloat(resolver, key, 1f)
        resolver.notifyChange(Settings.Global.getUriFor(key), null)
      }
      compose.mainClock.advanceTimeBy(560)
      assertFalse(still.sameAs(pixels()))
    } finally {
      Settings.Global.putString(resolver, key, original)
    }
  }
}
