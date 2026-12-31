package dev.deepu.fast.app.prompt

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.prompt.PromptSuggestion
import dev.deepu.fast.core.prompt.PromptSuggestionsSetting
import java.io.File
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PromptSuggestionUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val offer = PromptSuggestion(RunId("r"), "Run the tests and fix any failures")
  private var current by mutableStateOf<PromptSuggestion?>(offer)
  private val draft = TextFieldState()
  private val sent = mutableListOf<String>()
  private val send get() = compose.onNodeWithContentDescription("Send suggested prompt")
  private val dismiss get() = compose.onNodeWithContentDescription("Dismiss suggestion")
  private val edit get() = compose.onNodeWithContentDescription("Edit suggested prompt: ${offer.text}")

  private fun show() {
    compose.setContent {
      FastThemeProvider {
        Column {
          PromptSuggestionStrip(current, draft.text, draft::setTextAndPlaceCursorAtEnd, { sent.add(it) }, { current = null })
          BasicTextField(draft, inputTransformation = promptSuggestionInput(current))
        }
      }
    }
  }

  @Test fun typingHidesTheOfferAndOnlyAnEmptyDraftBringsItBack() {
    show()
    edit.assertIsDisplayed()
    val field = compose.onNode(hasSetTextAction())
    field.performTextInput("my draft")
    send.assertDoesNotExist()
    field.performTextClearance()
    edit.assertIsDisplayed()
    compose.runOnIdle { draft.setTextAndPlaceCursorAtEnd(" ") }
    edit.assertDoesNotExist()
    compose.runOnIdle { current = null }
    field.performTextClearance()
    send.assertDoesNotExist()
  }

  @Test fun tappingTheTextFillsAnEditableDraftWithoutSending() {
    show()
    edit.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    send.assertDoesNotExist()
    compose.onNode(hasSetTextAction()).performTextInput(" now")
    compose.runOnIdle {
      assertEquals(offer.text + " now", draft.text.toString())
      assertEquals(emptyList(), sent)
    }
  }

  @Test fun leadingSpaceAcceptsTheOfferAndOrdinarySpacesStayTyped() {
    show()
    val field = compose.onNode(hasSetTextAction())
    for (space in listOf(" ", "\u3000")) {
      field.performTextInput(space)
      field.assertTextEquals(offer.text)
      field.performTextInput(" ")
      field.assertTextEquals(offer.text + " ")
      field.performTextClearance()
    }
  }

  @Test fun sendIsOneTapAndLeavesTheDraftAlone() {
    show()
    send.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    compose.runOnIdle {
      assertEquals(listOf(offer.text), sent)
      assertEquals("", draft.text.toString())
    }
  }

  @Test fun swipeAndDismissButtonNeverFillOrSend() {
    show()
    edit.performTouchInput { swipeLeft() }
    edit.assertDoesNotExist()
    compose.runOnIdle { current = offer }
    dismiss.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    edit.assertDoesNotExist()
    compose.runOnIdle {
      assertEquals("", draft.text.toString())
      assertEquals(emptyList(), sent)
    }
  }

  @Test fun unsupportedAndReadOnlyHostsCannotToggleButWritableHostsCanReverseIt() {
    var setting by mutableStateOf(PromptSuggestionsSetting.Unsupported)
    var allowed by mutableStateOf(true)
    val changes = mutableListOf<Boolean>()
    compose.setContent {
      FastThemeProvider {
        PromptSuggestionsSettingRow(setting, allowed, {
          changes.add(it)
          setting = if (it) PromptSuggestionsSetting.On else PromptSuggestionsSetting.Off
        })
      }
    }
    val row = compose.onNodeWithText("Suggest next prompt")
    row.assertIsNotEnabled().assertIsOff().performTouchInput { click() }
    compose.runOnIdle {
      allowed = false
      setting = PromptSuggestionsSetting.On
    }
    row.assertIsNotEnabled().assertIsOn().performTouchInput { click() }
    compose.runOnIdle { allowed = true }
    row.assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
    row.assertIsOff().performClick()
    row.assertIsOn()
    compose.runOnIdle { assertEquals(listOf(false, true), changes) }
  }

  @Test fun narrowLayoutKeepsAllActionsVisibleInBothThemes() {
    var dark by mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(dark = dark) {
        Column(Modifier.background(Fast.colors.screen).padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
          PromptSuggestionStrip(offer, "", {}, {}, {})
          GroupedCard { PromptSuggestionsSettingRow(PromptSuggestionsSetting.On, true, {}) }
        }
      }
    }
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark = night }
      edit.assertIsDisplayed()
      dismiss.assertIsDisplayed()
      send.assertIsDisplayed()
      compose.onNodeWithText("Suggest next prompt").assertIsDisplayed()
      val directory = System.getenv("PROMPT_RENDER_DIR") ?: continue
      compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(directory, if (night) "dark.png" else "light.png").outputStream().use {
          check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
      }
    }
  }
}
