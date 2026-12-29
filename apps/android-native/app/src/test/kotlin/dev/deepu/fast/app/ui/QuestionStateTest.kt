package dev.deepu.fast.app.ui

import androidx.activity.ComponentActivity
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
  fun restoringChoicesKeepsOnlyTheSavedPromptsAndPreservesPickOrder() {
    val restore = StateRestorationTester(compose)
    var selections: MutableMap<String, List<String>>? = null
    restore.setContent { selections = rememberSelections("rq#0") }
    compose.runOnIdle {
      checkNotNull(selections)["scope"] = listOf("web", "api")
      selections = null
    }

    restore.emulateSavedInstanceStateRestore()

    compose.runOnIdle {
      assertEquals(mapOf("scope" to listOf("web", "api")), checkNotNull(selections).toMap())
    }
  }
}
