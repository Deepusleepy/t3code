package dev.deepu.fast.app.commands

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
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
