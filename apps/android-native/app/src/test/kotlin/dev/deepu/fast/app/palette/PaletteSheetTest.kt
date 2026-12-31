package dev.deepu.fast.app.palette

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.present.logicalProjectScopes
import java.io.File
import kotlin.test.*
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
  private val input get() = compose.onNode(hasSetTextAction())

  private fun showPalette() {
    compose.setContent {
      FastThemeProvider {
        CommandPaletteSheet(visible.value, engine, { visible.value = false }, events::add, events::add, events::add)
      }
    }
    input.assertIsFocused()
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
    compose.onNodeWithContentDescription("Close palette").performClick()
    compose.waitForIdle()
    assertFalse(visible.value)
    assertEquals(1, events.size)
  }

  @Test fun moveHideOpenAndRestoreWithoutRepinningOnOpen() {
    val prefs = TabLayoutPrefs()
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
    val prefs = TabLayoutPrefs()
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
