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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.prompt.PromptSuggestion
import dev.deepu.fast.core.prompt.PromptSuggestionsState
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
  private var attached by mutableStateOf(false)
  private var compositions = 0
  private val sent = mutableListOf<String>()
  private val send get() = compose.onNodeWithContentDescription("Send suggested prompt")
  private val dismiss get() = compose.onNodeWithContentDescription("Dismiss suggestion")
  private val edit get() = compose.onNodeWithContentDescription("Edit suggested prompt: ${offer.text}")

  private fun show() {
    compose.setContent {
      FastThemeProvider {
        Column {
          val focus = remember { FocusRequester() }
          val empty by remember { derivedStateOf { draft.text.isEmpty() } }
          SideEffect { compositions++ }
          PromptSuggestionStrip(
            current, empty, { draft.text.isEmpty() && !attached }, draft::setTextAndPlaceCursorAtEnd,
            { sent.add(it) }, { current = null }, onFocusComposer = { focus.requestFocus() }, hasAttachments = attached,
          )
          BasicTextField(draft, Modifier.focusRequester(focus), inputTransformation = promptSuggestionInput(current, attached))
        }
      }
    }
  }

  @Test fun typingHidesTheOfferAndOnlyAnEmptyDraftBringsItBack() {
    show()
    edit.assertIsDisplayed()
    val field = compose.onNode(hasSetTextAction())
    field.performTextInput("my")
    send.assertDoesNotExist()
    val before = compose.runOnIdle { compositions }
    field.performTextInput(" draft")
    compose.runOnIdle { assertEquals(before, compositions) }
    field.performTextClearance()
    edit.assertIsDisplayed()
    compose.runOnIdle { draft.setTextAndPlaceCursorAtEnd(" ") }
    edit.assertDoesNotExist()
    compose.runOnIdle { current = null }
    field.performTextClearance()
    send.assertDoesNotExist()
  }

  @Test fun tappingTheTextFillsAndFocusesTheComposerWithoutSending() {
    show()
    edit.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    send.assertDoesNotExist()
    compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput(" now")
    compose.runOnIdle {
      assertEquals(offer.text + " now", draft.text.toString())
      assertEquals(emptyList(), sent)
    }
  }

  @Test fun lateTapsCannotReplaceOrSendOverNewTextOrAttachments() {
    show()
    val fill = edit.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
    val submit = send.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
    compose.runOnIdle {
      draft.setTextAndPlaceCursorAtEnd("mine")
      fill()
      submit()
      assertEquals("mine", draft.text.toString())
      draft.setTextAndPlaceCursorAtEnd("")
      attached = true
      fill()
      submit()
      assertEquals("", draft.text.toString())
      assertEquals(emptyList(), sent)
    }
    compose.onNode(hasSetTextAction()).assertIsNotFocused()
    edit.assertDoesNotExist()
    send.assertDoesNotExist()
    val field = compose.onNode(hasSetTextAction())
    field.performTextInput(" ")
    field.assertTextEquals(" ")
    field.performTextClearance()
    compose.runOnIdle { attached = false }
    edit.assertIsDisplayed()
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

  @Test fun loadingOfflineUnsupportedAndReadOnlyExplainWhyTheToggleIsDisabled() {
    var setting by mutableStateOf<PromptSuggestionsState>(PromptSuggestionsState.Loading)
    compose.setContent {
      FastThemeProvider {
        PromptSuggestionsSettingRow(setting, { error("disabled toggle") })
      }
    }
    val row = compose.onNodeWithText("Suggest next prompt")
    for ((state, label) in listOf(
      PromptSuggestionsState.Loading to "Loading…",
      PromptSuggestionsState.Offline to "Host disconnected",
      PromptSuggestionsState.Unsupported to "Unavailable on this host",
      PromptSuggestionsState.ReadOnly(true) to "Only people with settings access can change this",
    )) {
      compose.runOnIdle { setting = state }
      compose.onNodeWithText(label).assertIsDisplayed()
      row.assertIsNotEnabled().performTouchInput { click() }
      if (state.enabled) row.assertIsOn() else row.assertIsOff()
    }
  }

  @Test fun savingDisablesTheSwitchAndFailedWritesCanBeRetriedAndReversed() {
    var setting by mutableStateOf(PromptSuggestionsState.Ready(false))
    val changes = mutableListOf<Boolean>()
    compose.setContent {
      FastThemeProvider {
        PromptSuggestionsSettingRow(setting, {
          changes.add(it)
          setting = setting.copy(saving = true, failed = false)
        })
      }
    }
    val row = compose.onNodeWithText("Suggest next prompt")
    row.assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
    compose.onNodeWithText("Saving…").assertIsDisplayed()
    row.assertIsNotEnabled().assertIsOff().performTouchInput { click() }
    compose.runOnIdle { setting = PromptSuggestionsState.Ready(false, failed = true) }
    compose.onNodeWithText("Couldn’t save. Tap to retry.").assertIsDisplayed()
    row.assertIsEnabled().assertIsOff().performClick()
    compose.onNodeWithText("Saving…").assertIsDisplayed()
    compose.runOnIdle { setting = PromptSuggestionsState.Ready(true) }
    row.assertIsOn().performClick()
    compose.runOnIdle { assertEquals(listOf(true, true, false), changes) }
  }

  @Test fun narrowLayoutKeepsAllActionsVisibleInBothThemes() {
    var dark by mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(dark = dark) {
        Column(Modifier.background(Fast.colors.screen).padding(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
          PromptSuggestionStrip(offer, true, { true }, {}, {}, {})
          GroupedCard { PromptSuggestionsSettingRow(PromptSuggestionsState.Ready(true), {}) }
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
