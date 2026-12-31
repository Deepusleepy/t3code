package dev.deepu.fast.app.commands

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.commands.BuiltIn
import dev.deepu.fast.core.commands.CommandCatalog
import dev.deepu.fast.core.commands.CommandSource
import dev.deepu.fast.core.commands.ComposerEdit
import dev.deepu.fast.core.commands.Kind
import dev.deepu.fast.core.commands.Suggestion
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp")
class ComposerSuggestionsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test fun pullRequestSkillAndInstructionTriggersRespectTheCursorAndCode() {
    val skill = Suggestion(Kind.Skill, "review", "Check the patch")
    val pull = Suggestion(Kind.Command, "123", "Fix the scroll jump")
    for ((word, item, result) in listOf(Triple("#12", pull, "#123"), Triple("\$rev", skill, "\$review"), Triple(":rev", skill, "Check the patch"))) {
      val source = "Read $word now"
      val trigger = checkNotNull(composerTrigger(source, 5 + word.length))
      assertEquals(word.first(), trigger.marker)
      assertEquals(word.drop(1), trigger.query)
      assertEquals(ComposerEdit("Read $result now", 6 + result.length, null), trigger.edit(source, item))
      for (prefix in listOf("link", "`code ", "```\n")) {
        assertEquals(null, composerTrigger(prefix + word, prefix.length + word.length))
      }
    }
  }

  @Test fun localCommandsAndAnEmptyPromptSuggestionNeverSendText() {
    val text = TextFieldState()
    val callbacks = mutableListOf<String>()
    compose.setContent {
      FastThemeProvider {
        Suggestions(text, { null }, {}, clear = { callbacks += "clear" }, usage = { callbacks += "usage" }, prompt = "Review the patch")
      }
    }
    compose.onNodeWithText("Review the patch").performClick()
    compose.onNodeWithText("Review the patch").assertDoesNotExist()
    compose.runOnIdle { assertEquals("Review the patch", text.text.toString()) }
    for (command in listOf("usage", "clear")) {
      compose.runOnIdle { text.setTextAndPlaceCursorAtEnd("/$command") }
      compose.onNodeWithText("/$command").performClick()
      compose.runOnIdle { assertEquals("", text.text.toString()) }
    }
    assertEquals(listOf("usage", "clear"), callbacks)
  }

  @Test fun catalogLoadsOnDemandAndOnlyRetriesFailedReads() {
    val text = TextFieldState()
    var reads = 0
    val source = object : CommandSource {
      override fun current() = true
      override suspend fun catalog(): CommandCatalog? {
        reads++
        return if (reads == 1) null else CommandCatalog.Empty
      }
      override suspend fun entries(query: String) = emptyList<Suggestion>()
    }
    compose.setContent {
      FastThemeProvider(dark = false) {
        ComposerSuggestions(text, source, setOf(BuiltIn.Model)) {}
      }
    }
    compose.runOnIdle { assertEquals(0, reads) }
    repeat(3) {
      compose.runOnIdle {
        text.edit {
          append("/")
          selection = TextRange(1)
        }
      }
      compose.onNodeWithText("/model").assertIsDisplayed()
      compose.runOnIdle { text.edit { replace(0, length, "") } }
      compose.onNodeWithText("/model").assertDoesNotExist()
    }
    compose.runOnIdle { assertEquals(2, reads) }
  }

  @Test fun pickingAFileEditsOnlyTheActiveWordAndDismissesTheTray() {
    val text = TextFieldState("Read @src now", TextRange(9))
    val source = object : CommandSource {
      override fun current() = true
      override suspend fun catalog() = CommandCatalog.Empty
      override suspend fun entries(query: String) = listOf(Suggestion(Kind.File, "src/$query.kt", "src"))
    }
    compose.setContent {
      FastThemeProvider(dark = true) {
        ComposerSuggestions(text, source, emptySet()) { edit ->
          text.edit {
            replace(0, length, edit.text)
            selection = TextRange(edit.cursor)
          }
        }
      }
    }
    compose.mainClock.advanceTimeBy(240)
    compose.onNodeWithText("src.kt").assertIsDisplayed()
    compose.runOnIdle {
      text.edit {
        replace(6, 9, "Main")
        selection = TextRange(10)
      }
    }
    compose.onNodeWithText("src.kt").assertIsDisplayed()
    compose.mainClock.advanceTimeBy(240)
    compose.onNodeWithText("Main.kt").assertIsDisplayed().performClick()
    compose.onNodeWithText("Main.kt").assertDoesNotExist()
    compose.runOnIdle {
      assertEquals("Read [Main.kt](src/Main.kt) now", text.text.toString())
      assertEquals(TextRange(text.text.length - 3), text.selection)
    }
  }

  @Test fun actionIsReturnedSeparatelyAndSelectionSuppressesCommands() {
    val text = TextFieldState("/cl", TextRange(0, 3))
    var picked: ComposerEdit? = null
    compose.setContent {
      FastThemeProvider(dark = false) {
        ComposerSuggestions(text, null, setOf(BuiltIn.Clear)) { picked = it }
      }
    }
    compose.onNodeWithText("/clear").assertDoesNotExist()
    compose.runOnIdle { text.edit { selection = TextRange(3) } }
    compose.onNodeWithText("/clear").performClick()
    compose.runOnIdle { assertEquals(ComposerEdit("", 0, BuiltIn.Clear), picked) }
  }
}
