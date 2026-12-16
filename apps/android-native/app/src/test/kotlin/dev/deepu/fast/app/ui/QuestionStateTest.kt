package dev.deepu.fast.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QuestionStateTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun choicesAndTypedAnswersOutliveARecreatedScreen() {
    val restore = StateRestorationTester(compose)
    var selections: MutableMap<String, List<String>>? = null
    var custom: Map<String, TextFieldState>? = null
    restore.setContent {
      selections = rememberSelections("rq#0")
      custom = rememberCustomAnswers("rq#0") { mapOf("branch" to TextFieldState()) }
    }
    compose.runOnIdle {
      selections!!["scope"] = listOf("api", "web")
      custom!!.getValue("branch").setTextAndPlaceCursorAtEnd("feature/x")
    }
    selections = null
    custom = null

    restore.emulateSavedInstanceStateRestore()

    compose.runOnIdle {
      assertEquals(mapOf("scope" to listOf("api", "web")), selections!!.toMap())
      assertEquals("feature/x", custom!!.getValue("branch").text.toString())
    }
  }
}
