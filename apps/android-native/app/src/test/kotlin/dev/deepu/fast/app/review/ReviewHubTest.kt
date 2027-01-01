package dev.deepu.fast.app.review

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.core.pulls.PullsSort
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.issues.IssueCategory
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import dev.deepu.fast.core.schedules.RunFilter
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReviewHubTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  @Test fun independentQueriesScopesFiltersAndScrollSurviveRoundTrip() {
    val state = ReviewState(ReviewPeer.Pulls)
    val lists = ReviewPeer.entries.mapIndexed { index, peer ->
      state.peer = peer
      state.current.apply {
        query = peer.title
        computer = EnvironmentId("host$index")
        scroll.requestScrollToItem(index + 1, index * 10)
      }
    }
    state.issues = state.issues.copy(category = IssueCategory.Closed)
    state.sort = PullsSort.Oldest
    state.kind = "Review"
    state.status = RunFilter.NeedsInput
    ReviewPeer.entries.forEachIndexed { index, peer ->
      state.peer = peer
      assertSame(lists[index], state.current)
      assertEquals(peer.title, state.current.query)
      assertEquals("host$index", state.current.computer?.value)
      assertEquals(index + 1, state.current.scroll.firstVisibleItemIndex)
      assertEquals(index * 10, state.current.scroll.firstVisibleItemScrollOffset)
    }
    assertEquals(PullsSort.Oldest, state.sort)
    assertEquals(IssueCategory.Closed, state.issues.category)
    assertEquals("Review", state.kind)
    assertEquals(RunFilter.NeedsInput, state.status)
  }

  @Test fun switchingPeersClosesTheWorkflowStreamAndReentryOpensJustOne() {
    val streams = CopyOnWriteArrayList<HostStream>()
    rig.host.onStream("workflows.subscribe") { stream ->
      streams.add(stream)
      stream.emit(Json.parseToJsonElement("""{"runs":[{"runId":"test","workflow":"Build","title":"Review build",
        "status":"running","updatedAt":"2027-01-01"}],"questions":[]}"""))
    }
    rig.pair()
    compose.setContent {
      FastThemeProvider { ReviewHub(rig.core, rig.core.environments.value, initial = ReviewPeer.Workflows) {} }
    }
    rig.waitFor("Review build")
    assertTrue(streams.single().open)
    compose.onNodeWithText("Workflows").performClick()
    compose.onNodeWithText("Issues").performClick()
    compose.onNodeWithContentDescription("Refresh issues").assertIsDisplayed()
    rig.waitFor { !streams.first().open }
    compose.onNodeWithText("Issues").performClick()
    compose.onNodeWithText("Workflows").performClick()
    rig.waitFor("Review build")
    assertEquals(2, streams.size)
    assertEquals(1, streams.count { it.open })
  }

  @Test fun titleMenuAndSearchRoundTripThroughAllThreeRoots() {
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("PRs").performClick()
    rig.waitFor("Pull requests")
    fun switch(from: String, to: String) {
      compose.onNodeWithContentDescription("Back").assertDoesNotExist()
      compose.onNodeWithText(from).performClick()
      compose.onNodeWithText(to).performClick()
    }
    fun search(name: String, text: String) {
      compose.onNodeWithContentDescription("Search $name").performClick()
      compose.onNode(hasSetTextAction()).performTextInput(text)
      compose.onNodeWithContentDescription("Done searching").performClick()
    }
    val refresh = compose.onNodeWithContentDescription("Refresh pull requests").getUnclippedBoundsInRoot()
    compose.onNodeWithText("Open").performClick()
    compose.onNodeWithText("Merged").performClick()
    search("pull requests", "fix-42")
    switch("Pull requests", "Issues")
    assertEquals(refresh, compose.onNodeWithContentDescription("Refresh issues").getUnclippedBoundsInRoot())
    compose.onNodeWithText("fix-42").assertDoesNotExist()
    search("issues", "regression")
    switch("Issues", "Workflows")
    assertEquals(refresh, compose.onNodeWithContentDescription("Refresh workflows").getUnclippedBoundsInRoot())
    compose.onNodeWithText("Needs you").assertIsDisplayed()
    compose.onNodeWithText("Running").performClick()
    compose.onNodeWithText("All").assertIsDisplayed()
    switch("Workflows", "Pull requests")
    compose.onNodeWithText("fix-42").assertIsDisplayed()
    compose.onNodeWithText("Merged").assertIsDisplayed()
    switch("Pull requests", "Issues")
    compose.onNodeWithText("regression").assertIsDisplayed()
    switch("Issues", "Workflows")
    compose.onNodeWithText("Running").assertIsSelected()
  }
}
