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

  @Test fun workspaceLabelsOmitTheAccountOnEachHost() {
    assertEquals("Developer/Projects/site", workspaceLabel("/Users/person/Developer/Projects/site/"))
    assertEquals("Projects/site", workspaceLabel("""C:\Users\person\Projects\site"""))
    assertEquals("work/app", workspaceLabel("/home/person/work/app"))
  }

  @Test fun footerIsFixedAndUsageReturnsDirectlyToTheThread() {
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
    usage.assertIsDisplayed()
    assertEquals(cells.last(), compose.onNodeWithText("Pin").fetchSemanticsNode().boundsInRoot)
    usage.performClick()
    compose.onNodeWithContentDescription("Filter computers").assertIsDisplayed()
    compose.onNodeWithText("Back to thread").assertDoesNotExist()
    compose.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
    compose.onNodeWithTag(TEXT_BOX).assertIsDisplayed()
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
    compose.onNodeWithText(title).performClick()
    compose.onNodeWithText("Provider limits").performScrollTo().performClick()
    compose.onNodeWithContentDescription("Filter computers").assertIsDisplayed()
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.onNodeWithTag(TEXT_BOX).assertIsDisplayed()
    compose.onNodeWithContentDescription("Close details").assertDoesNotExist()
  }
}
