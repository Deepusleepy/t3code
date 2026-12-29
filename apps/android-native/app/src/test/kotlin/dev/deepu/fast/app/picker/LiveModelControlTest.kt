package dev.deepu.fast.app.picker

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.present.ThreadStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-xhdpi")
class LiveModelControlTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)

  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  @Test
  fun typingAndChangingTheNextTurnPreservesTheDraftAndSendsNothing() {
    val ref = rig.pair("Fix scroll jump")
    val handle = rig.core.thread(ref)
    val field = TextFieldState()
    val claims = mutableIntStateOf(0)
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    compose.setContent {
      FastThemeProvider(dark = true) {
        val model by handle.model.collectAsStateWithLifecycle()
        Composer(field, claims, model.composer, model.composer.offer, { error("Unexpected send") }, liveModel = rememberLiveModelControl(rig.core, handle))
      }
    }
    val box = compose.onNode(hasTestTag(TEXT_BOX))
    box.performTextInput("Keep typing")
    compose.onNode(hasText("gpt-5.4")).performClick()
    rig.waitFor { compose.onAllNodes(hasText("GPT-5.3") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasText("GPT-5.3")).performClick()
    compose.onNode(hasText("Permissions")).performClick()
    compose.onNode(hasText("Ask first")).performClick()
    rig.waitFor { compose.onAllNodes(hasText("Apply") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasText("Apply")).performClick()
    rig.waitFor { !rig.shows("Apply") && rig.shows("GPT-5.3") }
    box.assert(hasText("Keep typing"))
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.header.runtime)
    assertEquals(listOf("thread.model-selection.set", "thread.runtime-mode.set"), rig.committed())
    assertEquals(emptyList<String>(), rig.world.ledger.texts())
    handle.close()
  }
}
