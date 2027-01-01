package dev.deepu.fast.app.palette

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.labs.FastLabsState
import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.present.logicalProjectScopes
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaletteSheetTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val rows = listOf(thread("Review changes"), thread("Fix scrolling", "Remote"), thread("Plan release"))
  private val projects = logicalProjectScopes(listOf(checkout("Studio"), checkout("Remote")), rows)
  private val engine = CommandPaletteEngine(projects, rows)
  private val visible = mutableStateOf(true)
  private val events = mutableListOf<Any>()
  private var dismissals = 0
  private val input get() = compose.onNode(hasSetTextAction())

  private fun showPalette() {
    compose.setContent {
      FastThemeProvider {
        CommandPaletteSheet(visible.value, engine, {
          dismissals++
          visible.value = false
        }, events::add, events::add, events::add)
      }
    }
    input.assertIsFocused()
  }

  private fun enter() {
    val view = ShadowDialog.getLatestDialog().window!!.decorView
    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
  }

  @Test fun doneUsesTheEditBeforeRecomposition() {
    showPalette()
    val field = input.fetchSemanticsNode().config
    compose.runOnUiThread {
      field[SemanticsActions.SetText].action!!(AnnotatedString("theme"))
      field[SemanticsActions.OnImeAction].action!!()
    }
    assertEquals(PaletteEntry.Command.ToggleTheme, events.single())
    assertEquals(1, dismissals)
  }

  @Test fun enterWithNoMatchStaysOpenBeforeRecomposition() {
    showPalette()
    val field = input.fetchSemanticsNode().config
    compose.runOnUiThread {
      field[SemanticsActions.SetText].action!!(AnnotatedString("[.*]"))
      enter()
    }
    assertEquals(0, dismissals)
    assertTrue(events.isEmpty())
    compose.onNodeWithText("No matches").assertIsDisplayed()
    input.performTextReplacement("theme")
    input.performImeAction()
    assertEquals(PaletteEntry.Command.ToggleTheme, events.single())
  }

  @Test fun twoSubmitsInOneFrameDispatchOnce() {
    showPalette()
    val done = input.fetchSemanticsNode().config[SemanticsActions.OnImeAction].action!!
    compose.runOnUiThread {
      done()
      done()
    }
    assertEquals(1, dismissals)
    assertEquals(PaletteEntry.Command.NewChat, events.single())
  }

  @Test fun cancelRejectsEnterUntilReopenedDuringExit() {
    showPalette()
    val cancel = compose.onNodeWithText("Cancel").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
    compose.mainClock.autoAdvance = false
    compose.runOnUiThread {
      cancel()
      enter()
    }
    assertEquals(1, dismissals)
    assertTrue(events.isEmpty())
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(64)
    input.assertExists()
    compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).assertDoesNotExist()
    compose.runOnUiThread { visible.value = true }
    compose.mainClock.autoAdvance = true
    input.performImeAction()
    assertEquals(2, dismissals)
    assertEquals(PaletteEntry.Command.NewChat, events.single())
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun escapeDismissesWithoutChoosingTheHighlightedButton() {
    showPalette()
    input.assertContentDescriptionEquals("Search everything")
    compose.onNodeWithText("New chat").assertIsSelected()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    val prefix = "a".repeat(199)
    input.performTextReplacement(prefix + "🚀")
    input.assertTextEquals(prefix)
    input.performKeyInput { pressKey(Key.Escape) }
    input.assertDoesNotExist()
    assertEquals(1, dismissals)
    assertTrue(events.isEmpty())
  }

  @Test fun typingAndSubmittingPicksTheFirstResultOnlyAndCloses() {
    showPalette()
    input.performTextInput("no-such-match")
    compose.onNodeWithText("No matches").assertIsDisplayed()
    input.performImeAction()
    assertTrue(events.isEmpty())
    input.performTextReplacement("theme")
    input.performImeAction()
    compose.onNode(hasSetTextAction()).assertDoesNotExist()
    assertEquals(PaletteEntry.Command.ToggleTheme, events.single())
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun physicalEnterOpensTheMatchingHostThread() {
    showPalette()
    input.performTextInput("scroll")
    compose.onNodeWithText("Remote · Atlas").assertIsDisplayed()
    input.performKeyInput { pressKey(Key.Enter) }
    compose.waitForIdle()
    assertEquals(rows[1].ref, events.single())
    assertFalse(visible.value)
  }

  @Test fun projectTapPreservesBothCheckoutsAndDismissDoesNotSelect() {
    showPalette()
    compose.onNodeWithText("Atlas").performClick()
    compose.waitForIdle()
    assertEquals(projects.single(), events.single())
    compose.runOnIdle { visible.value = true }
    compose.onNodeWithContentDescription("Cancel").performClick()
    compose.waitForIdle()
    assertFalse(visible.value)
    assertEquals(1, events.size)
  }

  @Test fun tabReplacementWaitsForSavedLayoutAndSurvivesReload() = runBlocking {
    val context = compose.activity.applicationContext
    val saved = """{"order":["home","inbox","pulls","usage","settings","issues","schedules"],"hidden":["inbox","schedules"]}"""
    context.getSharedPreferences("tabs", Context.MODE_PRIVATE).edit().putString("layout", saved).apply()
    val reading = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    val delayed = object : ContextWrapper(context) {
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        reading.complete(Unit)
        release.await()
        return super.getSharedPreferences(name, mode)
      }
    }
    val prefs = TabLayoutPrefs()
    val load = launch { prefs.load(delayed) }
    try {
      reading.await()
      compose.setContent { FastThemeProvider { TabCustomizationSheet(true, prefs) {} } }
      compose.onNodeWithText("Customize tabs").assertIsDisplayed()
      assertSame(TabLayout.Default, prefs.layout)
      compose.onNodeWithContentDescription("Show Inbox in tab bar").assertDoesNotExist()
      compose.onNodeWithContentDescription("Show Schedules in tab bar").assertDoesNotExist()
    } finally {
      release.countDown()
    }
    load.join()
    compose.onNodeWithContentDescription("Show Issues in tab bar").assertIsOn().performClick()
    compose.onNodeWithContentDescription("Show Schedules in tab bar").performScrollTo().performClick()
    val reopened = TabLayoutPrefs()
    reopened.load(context)
    assertEquals(setOf(TabDestination.Inbox, TabDestination.Issues), reopened.layout.hidden)
  }

  private fun loadedPrefs() = TabLayoutPrefs().also {
    runBlocking { it.load(compose.activity.applicationContext) }
  }

  @Test fun disabledInboxFreesASlotAndReorderingSkipsIt() {
    val prefs = loadedPrefs()
    compose.setContent {
      CompositionLocalProvider(LocalFastLabs provides FastLabsState(inboxEnabled = false)) {
        FastThemeProvider { TabCustomizationSheet(true, prefs) {} }
      }
    }
    compose.onNodeWithText("Inbox").assertDoesNotExist()
    compose.onNodeWithContentDescription("Move Pulls up").performClick()
    assertEquals(TabDestination.Pulls, prefs.layout.visible.first())
    assertTrue(TabDestination.Inbox in prefs.layout.visible)
    compose.onNodeWithContentDescription("Show Issues in tab bar").assertIsEnabled().performClick()
    compose.onNodeWithContentDescription("Show Schedules in tab bar").assertIsNotEnabled()
    compose.onNodeWithText("Inbox").assertDoesNotExist()
    assertEquals(listOf(TabDestination.Pulls, TabDestination.Chats, TabDestination.Usage, TabDestination.Settings, TabDestination.Issues),
      loadedPrefs().layout.visible)
  }

  @Test fun moveHideOpenAndRestoreWithoutRepinningOnOpen() {
    val prefs = loadedPrefs()
    compose.setContent {
      FastThemeProvider {
        if (visible.value) TabCustomizationSheet(true, prefs) { visible.value = false }
        else MoreDestinations(prefs.layout, events::add)
      }
    }
    compose.onNodeWithContentDescription("Show Chats in tab bar").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Move Inbox up").assertHeightIsAtLeast(48.dp).performClick()
    compose.runOnIdle { assertEquals(TabDestination.Inbox, prefs.layout.visible.first()) }
    compose.onNodeWithContentDescription("Show Inbox in tab bar").performClick()
    compose.onNodeWithContentDescription("Close tab editor").performClick()
    compose.onNodeWithText("Inbox").performClick()
    compose.runOnIdle {
      assertEquals(TabDestination.Inbox, events.single())
      assertTrue(TabDestination.Inbox in prefs.layout.hidden)
      visible.value = true
    }
    compose.onNodeWithContentDescription("Show Inbox in tab bar").performClick()
    compose.runOnIdle { assertEquals(TabDestination.Inbox, prefs.layout.visible.first()) }
    compose.onNodeWithText("Reset to default").performScrollTo().performClick()
    compose.runOnIdle { assertEquals(TabLayout.Default.visible, prefs.layout.visible) }
  }

  @Test fun light() = render(false)
  @Test fun dark() = render(true)

  private fun render(dark: Boolean) {
    val folder = System.getenv("PALETTE_SHOTS")
    org.junit.Assume.assumeNotNull(folder)
    val prefs = loadedPrefs()
    compose.setContent {
      FastThemeProvider(dark) {
        Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
          if (visible.value) CommandPaletteSheet(true, engine, {}, {}, {}, {})
          else TabCustomizationSheet(true, prefs) {}
        }
      }
    }
    fun shot(name: String) = compose.runOnIdle {
      val window = compose.activity.window.decorView
      val image = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(image)
      window.draw(canvas)
      ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
      File(folder, "$name-${if (dark) "dark" else "light"}.png").outputStream().use {
        image.compress(Bitmap.CompressFormat.PNG, 100, it)
      }
    }
    shot("palette")
    compose.runOnIdle { visible.value = false }
    shot("tabs")
  }
}
