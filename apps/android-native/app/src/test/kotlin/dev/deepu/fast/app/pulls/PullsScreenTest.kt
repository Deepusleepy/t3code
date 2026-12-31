package dev.deepu.fast.app.pulls

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.LinkStatus
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PullsScreenTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private var visible by mutableStateOf(true)
  private lateinit var store: PullRequestsStore
  private var opened: ThreadRef? = null
  private val list = "pullRequests.list"
  private val other = ThreadRef(EnvironmentId("second"), ThreadId("chat"))
  private val entry = """{"host":"github.com","projectId":"p","repository":"garden/mobile","number":12,
    "title":"Improve search results","state":"open","viewerReviewRequested":true,"checksState":"passing",
    "author":{"login":"alex"},"url":"https://github.com/garden/mobile/pull/12","headBranch":"search","baseBranch":"main"}"""

  private fun success(json: String) = Reply.Success(Json.parseToJsonElement(json))

  private fun page(entries: String, cursors: String = "{}") =
    success("""{"entries":[$entries],"viewers":{},"providers":[],"errors":[],"truncated":false,"nextCursors":$cursors}""")

  private fun show(
    diff: PullRequestDiffTransport? = null,
    comments: ThreadComments? = null,
    links: List<ThreadPullRequestLink> = emptyList(),
    dark: Boolean = false,
  ) {
    rig.host.latencyMs = 0
    rig.host.onCall("pullRequests.invalidate") { success("{}") }
    rig.pair()
    val host = rig.core.environments.value.single().copy(label = "Laptop", link = LinkStatus.Online)
    val computers = listOf(host, host.copy(id = other.environmentId, label = "Studio", link = LinkStatus.Offline))
    compose.setContent {
      FastThemeProvider(dark) {
        store = rememberPullsStore(rig.core, diff)
        if (visible) PullsScreen(store, computers, links = links, threadTitle = { "Review search" }, comments = comments) { env, id ->
          opened = ThreadRef(env, id)
        }
      }
    }
  }

  private fun click(text: String) = compose.onNodeWithText(text).performClick()
  private fun filter(text: String) = compose.onNode(hasText(text) and isSelectable()).performScrollTo().performClick()
  private fun scroll(text: String) = compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
  private fun refresh() = compose.onNodeWithContentDescription("Refresh pull requests").performClick()

  @Test fun onlyVisibleVisitsReadAndLeavingCancelsAnOpenSelection() {
    visible = false
    rig.host.onCall(list) { page(entry) }
    rig.host.onCall("pullRequests.detail") { Reply.Silent }
    show()
    compose.runOnIdle {
      assertTrue(rig.host.requestsFor(list).isEmpty())
      visible = true
    }
    rig.waitFor("Improve search results")
    click("Improve search results")
    rig.waitFor("Loading overview…")
    compose.runOnIdle { visible = false }
    compose.runOnIdle {
      assertNull(store.state.value.selected)
      assertEquals(1, store.state.value.sources.size)
      assertEquals(1, rig.host.requestsFor(list).size)
      rig.host.onCall(list) { page(entry.replace("Improve search results", "New on return")) }
      visible = true
    }
    rig.waitFor("New on return")
    assertEquals(2, rig.host.requestsFor(list).size)
  }

  @Test fun filtersAndSearchAreLocalAndLinkedChatsKeepTheirOwnComputer() {
    val draft = entry.replace("12", "13").replace("Improve search results", "Design draft")
      .replace("passing", "pending").replace("true", "false,\"isDraft\":true")
    val merged = entry.replace("12", "14").replace("Improve search results", "Released").replace("open", "merged")
    val closed = entry.replace("12", "15").replace("Improve search results", "Rejected").replace("open", "closed")
    rig.host.onCall(list) { page("$entry,$draft,$merged,$closed") }
    show(links = PullRequestCodec.threadLinks(other, """[{"host":"github.com","repository":"garden/mobile",
      "number":12,"source":"manual","url":"https://github.com/garden/mobile/pull/12"}]"""))
    rig.waitFor("Passing")
    compose.onNodeWithText("Draft").assertExists()
    compose.onNodeWithText("Pending").assertExists()
    click("Review search")
    assertEquals(other, opened)
    filter("Needs review")
    compose.onNodeWithText("Design draft").assertDoesNotExist()
    compose.onNodeWithText("Improve search results").assertExists()
    filter("Merged")
    compose.onNodeWithText("Released").assertExists()
    compose.onNodeWithText("Rejected").assertDoesNotExist()
    filter("Closed")
    compose.onNodeWithText("Rejected").assertExists()
    compose.onNodeWithText("Released").assertDoesNotExist()
    filter("All")
    compose.onNode(hasSetTextAction()).performTextInput("#14")
    compose.onNodeWithText("Released").assertExists()
    compose.onNodeWithText("Design draft").assertDoesNotExist()
    compose.onNodeWithContentDescription("Clear search").performClick()
    click("Pull requests")
    click("Studio")
    compose.onNodeWithText("Improve search results").assertDoesNotExist()
    click("Pull requests")
    click("Laptop")
    compose.onNodeWithText("Improve search results").assertExists()
    assertEquals(1, rig.host.requestsFor(list).size)
  }

  @Test fun continuationKeepsRowsAndFailedRefreshMarksThemStaleUntilACompleteEmptyResult() {
    val second = entry.replace("12", "19").replace("Improve search results", "Older change").replace("passing", "failing")
    rig.host.onCall(list) { if ("cursors" in it.payload) page(second) else page(entry, """{"garden":"next"}""") }
    show()
    rig.waitFor("Load more")
    click("Load more")
    rig.waitFor("Failing")
    compose.onNodeWithText("Improve search results").assertExists()
    compose.onNodeWithText("Load more").assertDoesNotExist()
    assertEquals("""{"garden":"next"}""", rig.host.requestsFor(list).last().payload["cursors"].toString())
    rig.host.onCall(list) { success("{}") }
    refresh()
    rig.waitFor("Laptop · Couldn’t read the response")
    compose.onAllNodesWithText("Out of date").onFirst().assertExists()
    compose.onNodeWithText("Older change").assertExists()
    rig.host.onCall(list) { page("") }
    refresh()
    rig.waitFor("No pull requests")
    compose.onNodeWithText("Older change").assertDoesNotExist()
  }

  private fun details(supportsDiff: Boolean = true) {
    rig.host.onCall(list) { page(entry) }
    rig.host.onCall("pullRequests.detail") {
      success(entry.dropLast(1) + ""","body":"**Search by repository**","changedFiles":2,"reviewDecision":"review-required",
        "reviewers":[{"login":"sam"}],"checks":[{"name":"Android build","status":"failure"}],
        "workflowApprovalsRequired":1,"capabilities":{"diff":$supportsDiff}}""")
    }
    rig.host.onCall("pullRequests.activity") {
      success("""{"comments":[{"id":"1","author":{"login":"alex"},"body":"Ready for review"}],
        "commentCount":1,"commentsTruncated":false,"commits":[],"currentApprovers":[{"login":"jo"}],
        "reviewThreads":[{"id":"inline","path":"Search.kt","line":7,"comments":[{"id":"2","body":"Handle empty input"}],
          "commentCount":2,"nextCommentsCursor":"more"}],"overviewThreads":[{"id":"summary","isResolved":true,
          "comments":[{"id":"3","body":"Looks good"}]}]}""")
    }
    rig.host.onCall("pullRequests.linkedThreads") {
      success("""{"threads":[{"id":"chat1","projectId":"p","title":"Search implementation"}]}""")
    }
  }

  private fun open() {
    rig.waitFor("Improve search results")
    click("Improve search results")
    rig.waitFor("Search by repository")
  }

  @Test fun overviewRefreshesChecksAndDiscussionContinuesTheCorrectReviewThread() {
    details()
    rig.host.onCall("pullRequests.checks") {
      success("""{"state":"open","checks":[{"name":"Android build","status":"success"}],"workflowApprovalsRequired":0}""")
    }
    val replies = ThreadComments { ref, id, cursor ->
      assertEquals(12, ref.key.number)
      assertEquals("inline", id)
      assertEquals("more", cursor)
      val activity = PullRequestCodec.activity("""{"comments":[{"id":"4","body":"Fixed now"}],"commentCount":1,
        "commentsTruncated":false,"reviewThreads":[],"commits":[]}""")
      CommentPage(activity.comments, null)
    }
    show(comments = replies, dark = true)
    open()
    compose.onNodeWithText("Workflow approvals required").assertExists()
    rig.waitFor("Search implementation")
    click("Search implementation")
    assertEquals(ThreadRef(rig.core.environments.value.single().id, ThreadId("chat1")), opened)
    scroll("Approved by · @jo")
    scroll("Reviewers · @sam")
    scroll("Android build")
    compose.onNodeWithText("Failure").assertExists()
    compose.onNodeWithContentDescription("Refresh checks").performClick()
    rig.waitFor("Success")
    click("Discussion")
    rig.waitFor("Ready for review")
    rig.waitFor("Looks good")
    compose.onNodeWithText("Search.kt:7 · Unresolved").assertExists()
    rig.waitFor("Handle empty input")
    click("Load more replies")
    rig.waitFor("Fixed now")
    compose.onNodeWithText("Load more replies").assertDoesNotExist()
    click("Overview")
    scroll("Passing")
    compose.onNodeWithText("Workflow approvals required").assertDoesNotExist()
    compose.onNodeWithContentDescription("Back").performClick()
    rig.waitFor("Improve search results")
  }

  @Test fun filesReadOnDemandAndOnlyWithheldPathsCanRequestAnIndividualPatch() {
    details()
    val calls = CopyOnWriteArrayList<PullRequestDiffRequest>()
    show(diff = PullRequestDiffTransport { request ->
      calls.add(request)
      when {
        request.path != null -> """{"patch":"diff --git a/Search.kt b/Search.kt\n@@ -1 +1 @@\n-old\n+new\n"}"""
        request.cursor != null -> """{"patch":"","omittedFileStats":[{"path":"Search.kt","additions":10}]}"""
        else -> """{"patch":"diff --git a/cut b/cut\n@@ -1 +1 @@\n-one\n","truncated":true,
          "nextCursor":"page2","withheldFilesReadable":true}"""
      }
    })
    open()
    assertTrue(calls.isEmpty())
    click("Files")
    rig.waitFor("Patch cut short. Some lines are missing.")
    compose.onNodeWithText("Load file").assertDoesNotExist()
    click("Next files")
    rig.waitFor("File withheld")
    click("Load file")
    rig.waitFor { compose.onAllNodesWithContentDescription("New line 1").fetchSemanticsNodes().isNotEmpty() }
    assertEquals(listOf(null, "page2", null), calls.map { it.cursor })
    assertEquals(listOf(null, null, "Search.kt"), calls.map { it.path })
    click("Back to files")
    rig.waitFor("File withheld")
    click("Previous files")
    rig.waitFor("Next files")
    click("Discussion")
    click("Files")
    compose.onNodeWithText("Next files").assertExists()
    assertEquals(5, calls.size)
  }

  @Test fun anActivityErrorDoesNotHideTheOverviewOrEnableUnsupportedDiffReads() {
    details(supportsDiff = false)
    rig.host.onCall("pullRequests.activity") { success("{}") }
    val calls = CopyOnWriteArrayList<PullRequestDiffRequest>()
    show(diff = PullRequestDiffTransport {
      calls.add(it)
      "{}"
    })
    open()
    click("Discussion")
    rig.waitFor("Discussion · Couldn’t read the response")
    click("Files")
    rig.waitFor("This computer doesn’t provide pull request diffs.")
    assertTrue(calls.isEmpty())
    click("Overview")
    rig.waitFor("Search by repository")
  }

  @Test fun withheldFilesWithoutCapabilityHaveNoLoadAction() {
    details()
    show(diff = PullRequestDiffTransport { """{"patch":"","omittedFileStats":[{"path":"private.txt"}]}""" })
    open()
    click("Files")
    rig.waitFor("File withheld")
    compose.onNodeWithText("Load file").assertDoesNotExist()
  }
}
