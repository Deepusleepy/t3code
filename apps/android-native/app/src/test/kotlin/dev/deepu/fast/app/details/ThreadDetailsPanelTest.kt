package dev.deepu.fast.app.details

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.ui.TEXT_BOX
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h540dp-xhdpi")
class ThreadDetailsPanelTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  @Test fun footerIsFixedAndTheMenuRestoresItsScrollAfterVisitingUsage() {
    val title = "Fix scroll jump"
    rig.pair(title)
    rig.show()
    rig.waitFor(title)
    compose.onNodeWithText(title).performClick()
    rig.waitFor { compose.onAllNodesWithTag(TEXT_BOX).fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText(title).performClick()
    rig.waitFor("Usage")
    val cells = listOf("Snooze…", "Settle", "Pin").map {
      compose.onNodeWithText(it).assertIsDisplayed().assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
    }
    for (cell in cells) assertEquals(cells.first().width, cell.width, 1f)
    val usage = compose.onNodeWithText("Usage")
    usage.assertHeightIsAtLeast(48.dp).performScrollTo()
    val top = usage.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
    assertEquals(cells.last(), compose.onNodeWithText("Pin").fetchSemanticsNode().boundsInRoot)
    usage.performClick()
    rig.waitFor("Back to thread")
    compose.onAllNodesWithText("Usage").assertCountEquals(2)
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    rig.waitFor("Usage")
    compose.onNodeWithContentDescription("Close details").assertExists()
    assertEquals(top, usage.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
  }
}
