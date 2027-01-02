package dev.deepu.fast.app.pulls

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.app.nav.prepareDraft
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.newthread.ProjectPick
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.runtime.LinkStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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

  private fun page(entries: String, cursors: String = "{}", providers: String = "[]") =
    success("""{"entries":[$entries],"viewers":{},"providers":$providers,"errors":[],"truncated":false,"nextCursors":$cursors}""")

  private fun show(
    diff: PullRequestDiffTransport? = null,
    comments: ThreadComments? = null,
    links: List<ThreadPullRequestLink> = emptyList(),
    dark: Boolean = false,
    agent: StartAgent? = null,
  ) {
    rig.host.latencyMs = 0
    rig.host.onCall("pullRequests.routing") { success("""{"accountId":"account","host":"github.com","viewer":"sam"}""") }
    rig.host.onCall("pullRequests.invalidate") { success("{}") }
    rig.pair()
    val host = rig.core.environments.value.single().copy(label = "Laptop", link = LinkStatus.Online)
    val computers = listOf(host, host.copy(id = other.environmentId, label = "Studio", link = LinkStatus.Offline))
    compose.setContent {
      FastThemeProvider(dark) {
        if (!visible) return@FastThemeProvider
        store = rememberPullsStore(rig.core, diff)
        FastSheetHost {
          PullsScreen(store, computers, links = links, threadTitle = { "Review search" }, comments = comments, onStartAgent = agent) { env, id ->
            opened = ThreadRef(env, id)
          }
        }
      }
    }
  }

  private fun click(text: String) = compose.onNodeWithText(text).performClick()
  private fun statusMenu() = compose.onNode(hasText(store.state.value.search.status.label) and hasAnyAncestor(hasScrollAction()) and !hasAnyAncestor(hasScrollToIndexAction()))
  private fun filter(text: String) {
    if (text != "Filters") statusMenu().performClick()
    compose.onNode(hasText(text) and isSelectable()).performScrollTo().performClick()
  }
  private fun scroll(text: String) = compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
  private fun refresh() = compose.onNodeWithContentDescription("Refresh pull requests").performClick()

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun assignedAndMentionedOpenOnlyTheSelectedGitHubRepository() {
    val opened = mutableListOf<String>()
    val browser = object : UriHandler {
      override fun openUri(uri: String) { opened.add(uri) }
    }
    compose.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalUriHandler provides browser) {
          PullFiltersSheet(PullSearch(repository = "github.com/garden/mobile"), {}) {}
        }
      }
    }
    click("Drafts only")
    for (label in listOf("Assigned", "Mentioned")) compose.onNodeWithText(label).performScrollTo().performClick()
    assertEquals(listOf("assignee", "mentions").map {
      "https://github.com/pulls?q=is:pr $it:@me repo:garden/mobile is:open draft:true"
    }, opened.map { Uri.decode(it) })
  }

  private fun sendUnconfirmedComment() {
    rig.world.scopes += " source-control:write"
    details()
    rig.host.onCall("pullRequests.detail") {
      success(entry.dropLast(1) + ""","body":"Search by repository","viewer":"sam","headSha":"head","checks":[],
        "capabilities":{"comment":true},"viewerPermissions":{"comment":true}}""")
    }
    rig.host.onCall("pullRequests.comment") { Reply.Die("Lost response") }
    show()
    open()
    click("Add comment")
    compose.onNodeWithContentDescription("Message").performTextInput("Thanks")
    click("Post comment")
    rig.waitFor("Unconfirmed. Refresh before sending again.")
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun newStoreRestoresTheDraftAndSearchWithoutResubmitting() {
    sendUnconfirmedComment()
    compose.onNodeWithContentDescription("Message").performTextReplacement("Still editing")
    compose.runOnIdle {
      val before = checkNotNull(store.state.value.selected)
      val search = PullSearch("Garden", computer = before.ref.environment, filters = PullFilters(label = "mobile"))
      store.search(search)
      val model = androidx.lifecycle.ViewModelProvider(compose.activity)[PullsModel::class.java]
      val saved = checkNotNull(model.snapshot(compose.activity.cacheDir.resolve("pull-drafts")))
      val next = PullsModel().apply { restoreOnce(saved) }.store(rig.core, null)
      try {
        assertEquals(search, next.state.value.search)
        val restored = checkNotNull(next.state.value.selected)
        assertEquals(before.ref, restored.ref)
        assertEquals(before.draftTarget, restored.draftTarget)
        assertEquals("Still editing", restored.body)
        assertEquals(DraftStatus.CheckDiscussion, restored.draftStatus)
        assertFalse(restored.canAnnotate)
        assertEquals(1, rig.host.requestsFor("pullRequests.comment").size)
      } finally {
        next.close()
      }
    }
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun refreshClosesAnAlreadyPostedCommentWithoutOfferingToResend() {
    sendUnconfirmedComment()
    rig.host.onCall("pullRequests.activity") {
      success("""{"comments":[{"id":"posted","author":{"login":"sam"},"body":"Thanks"}],
        "commentCount":1,"commentsTruncated":false,"commits":[],"reviewThreads":[]}""")
    }
    compose.onNodeWithText("Refresh").performScrollTo().performClick()
    rig.waitFor("Already posted")
    compose.onNodeWithText("Post comment").assertDoesNotExist()
    click("Discussion")
    rig.waitFor("Thanks")
    click("Add comment")
    compose.onNodeWithContentDescription("Message").assertTextEquals("")
    assertEquals(1, rig.host.requestsFor("pullRequests.comment").size)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun refreshShowsDiscussionBeforeResumingAnUnconfirmedDraft() {
    sendUnconfirmedComment()
    compose.onNodeWithText("Refresh").performScrollTo().performClick()
    rig.waitFor("Ready for review")
    compose.onNodeWithText("Post comment").assertDoesNotExist()
    compose.onNodeWithText("Add comment").assertDoesNotExist()
    click("Resume draft")
    compose.onNodeWithContentDescription("Message").assertTextContains("Thanks")
    compose.onNodeWithText("Post comment").assertIsEnabled()
    assertEquals(1, rig.host.requestsFor("pullRequests.comment").size)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun viewPrPreservesAnEditedUnconfirmedCommentAndStillRequiresRefresh() {
    sendUnconfirmedComment()
    val message = compose.onNodeWithContentDescription("Message")
    message.performTextReplacement("Updated")
    compose.onNodeWithText("View PR").performScrollTo().performClick()
    rig.waitFor("Ready for review")
    click("Resume draft")
    message.assertTextContains("Updated")
    compose.onNodeWithText("Post comment").assertIsNotEnabled()
    assertEquals(1, rig.host.requestsFor("pullRequests.comment").size)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun unconfirmedCommentRequiresInlineRefreshAndKeepsTheDraft() {
    sendUnconfirmedComment()
    val message = compose.onNodeWithContentDescription("Message")
    message.performTextReplacement("Thanks again")
    compose.onNodeWithText("Post comment").assertIsNotEnabled()
    compose.onNodeWithText("Refresh").assertIsEnabled().performScrollTo().performClick()
    rig.waitFor("Ready for review")
    compose.onNodeWithText("Post comment").assertDoesNotExist()
    click("Resume draft")
    message.assertTextContains("Thanks again")
    compose.onNodeWithText("Post comment").assertIsEnabled()
    assertEquals(1, rig.host.requestsFor("pullRequests.comment").size)
    assertEquals(2, rig.host.requestsFor("pullRequests.activity").size)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun reviewActionsPostAgainstTheSelectedThreadAndRefreshPermissions() {
    rig.world.scopes += " source-control:write"
    details()
    rig.host.onCall("pullRequests.detail") {
      success(entry.dropLast(1) + ""","body":"Search by repository","headSha":"head","mergeability":"conflicting","checks":[],
        "capabilities":{"comment":true,"review":{"reply":true,"resolve":true,"verdicts":["comment","approve","request-changes"]}},
        "viewerPermissions":{"comment":true,"resolve":true,"verdicts":["comment","approve","request-changes"]}}""")
    }
    rig.host.onCall("pullRequests.activity") {
      val resolved = rig.host.requestsFor("pullRequests.setThreadResolution").size == 1
      success("""{"comments":[],"commentCount":0,"commentsTruncated":false,"commits":[],"reviewThreads":[
        {"id":"inline","path":"Main.kt","line":2,"isResolved":$resolved,"comments":[{"id":"c","body":"Why?"}]}]}""")
    }
    listOf("comment", "submitReview", "replyToThread", "setThreadResolution").forEach { method ->
      rig.host.onCall("pullRequests.$method") { success("null") }
    }
    show(dark = true)
    open()
    compose.onNodeWithText("Conflicts").assertExists()
    click("Add comment")
    compose.onNodeWithText("Post comment").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Message").performTextInput("Thanks")
    click("Post comment")
    rig.waitFor { rig.host.requestsFor("pullRequests.comment").size == 1 && rig.shows("Review") }
    click("Review")
    click("Request changes")
    compose.onNodeWithText("Submit review").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Message").performTextInput("Please cover this case")
    assertEquals("", compose.runOnIdle { store.state.value.selected?.body })
    click("Approve")
    click("Request changes")
    compose.onNodeWithContentDescription("Message").assertTextContains("Please cover this case")
    click("Submit review")
    rig.waitFor { rig.host.requestsFor("pullRequests.submitReview").size == 1 && rig.shows("Review") }
    val review = rig.host.requestsFor("pullRequests.submitReview").single().payload
    assertEquals("\"Please cover this case\"", review["body"].toString())
    assertEquals("\"request-changes\"", review["verdict"].toString())
    assertEquals("\"head\"", review["expectedHeadSha"].toString())
    click("Discussion")
    rig.waitFor("Reply")
    click("Reply")
    compose.onNodeWithContentDescription("Message").performTextInput("Fixed")
    click("Post reply")
    rig.waitFor { rig.host.requestsFor("pullRequests.replyToThread").size == 1 && rig.shows("Resolve") }
    assertEquals("\"inline\"", rig.host.requestsFor("pullRequests.replyToThread").single().payload["threadId"].toString())
    click("Resolve")
    rig.waitFor("Reopen")
    click("Reopen")
    rig.waitFor("Resolve")
    assertEquals(listOf("true", "false"), rig.host.requestsFor("pullRequests.setThreadResolution").map { it.payload["resolved"].toString() })
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun filterSheetAndDirectLookupSurviveRemovingTheEntireTab() {
    details()
    rig.host.onCall(list) { page(entry.dropLast(1) + ""","labels":[{"name":"bug"}]}""") }
    show()
    rig.waitFor("Improve search results")
    filter("Filters")
    compose.onNode(hasText("Reviewer") and isSelectable()).performClick()
    compose.onNode(hasText("Passing") and isSelectable()).performClick()
    compose.onNodeWithContentDescription("Label").performTextInput("bug")
    compose.onNodeWithText("Apply filters").performScrollTo().performClick()
    rig.waitFor("Improve search results")
    assertEquals("\"reviewing\"", rig.host.requestsFor(list).last().payload["involvement"].toString())
    compose.onNodeWithContentDescription("Search pull requests").performClick()
    compose.onNodeWithContentDescription("Search pull requests").performTextInput("https://github.com/garden/mobile/pull/42")
    rig.waitFor("Open #42")
    click("Open #42")
    rig.waitFor { rig.host.requestsFor("pullRequests.detail").isNotEmpty() }
    assertEquals("42", rig.host.requestsFor("pullRequests.detail").single().payload["number"].toString())
    compose.onNodeWithContentDescription("Back").performClick()
    compose.onNodeWithContentDescription("Clear search").performClick()
    compose.onNodeWithContentDescription("Search pull requests").performTextInput("#12")
    open()
    click("Discussion")
    rig.waitFor("Ready for review")
    compose.runOnIdle { visible = false }
    compose.waitForIdle()
    compose.runOnIdle { visible = true }
    rig.waitFor("Ready for review")
    compose.onNodeWithContentDescription("Back").performClick()
    compose.onNode(hasText("#12") and !hasClickAction()).assertExists()
    compose.onNode(hasText("Filters") and isSelectable()).assertIsSelected()
  }

  @Test fun onlyVisibleVisitsReadAndLeavingCancelsPendingReads() {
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
      assertEquals(12, store.state.value.selected?.ref?.key?.number)
      assertTrue(store.state.value.selected!!.loading.isEmpty())
      assertEquals(1, store.state.value.sources.size)
      assertEquals(1, rig.host.requestsFor(list).size)
      rig.host.onCall(list) { page(entry.replace("Improve search results", "New on return")) }
      visible = true
    }
    rig.waitFor("Loading overview…")
    compose.onNodeWithContentDescription("Back").performClick()
    rig.waitFor("Improve search results")
    assertEquals(1, rig.host.requestsFor(list).size)
    refresh()
    rig.waitFor("New on return")
    assertEquals(2, rig.host.requestsFor(list).size)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun statusReloadsWhileSearchAndComputerFiltersStayLocal() {
    val draft = entry.replace("12", "13").replace("Improve search results", "Design draft")
      .replace("passing", "pending").replace("true", "false,\"isDraft\":true")
    val merged = entry.replace("12", "14").replace("Improve search results", "Released").replace("open", "merged")
    val closed = entry.replace("12", "15").replace("Improve search results", "Rejected").replace("open", "closed")
    rig.host.onCall(list) {
      when (it.payload.getValue("state").jsonPrimitive.content) {
        "open" -> page("$entry,$draft")
        "closed" -> page(closed)
        "merged" -> page(merged)
        "all" -> page("$entry,$draft,$merged,$closed")
        else -> error("Unexpected state")
      }
    }
    show(links = PullRequestCodec.threadLinks(other, """[{"host":"github.com","repository":"garden/mobile",
      "number":12,"source":"manual","url":"https://github.com/garden/mobile/pull/12"}]"""))
    rig.waitFor { compose.onAllNodes(hasStateDescription("Passing")).fetchSemanticsNodes().isNotEmpty() }
    statusMenu().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    compose.onNodeWithContentDescription("Draft").assertExists()
    compose.onNodeWithContentDescription("Pending").assertExists()
    compose.onNodeWithText("Review search").assertTextContains("Studio")
    compose.onNodeWithText("Review search").performScrollTo().assertIsDisplayed().performClick()
    compose.waitForIdle()
    assertEquals(other, opened)
    filter("Needs review")
    compose.onNodeWithText("Design draft").assertDoesNotExist()
    compose.onNodeWithText("Improve search results").assertExists()
    filter("Merged")
    rig.waitFor("Released")
    compose.onNodeWithText("Rejected").assertDoesNotExist()
    filter("Closed")
    rig.waitFor("Rejected")
    compose.onNodeWithText("Released").assertDoesNotExist()
    filter("All")
    rig.waitFor("Improve search results")
    compose.onNodeWithContentDescription("Search pull requests").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("#14")
    compose.onNodeWithText("Released").assertExists()
    compose.onNodeWithText("Design draft").assertDoesNotExist()
    compose.onNodeWithContentDescription("Clear search").performClick()
    compose.onNodeWithContentDescription("Done searching").performClick()
    click("Filters")
    click("All computers")
    compose.onNode(hasText("Studio") and isSelectable()).performClick()
    compose.onNodeWithText("Apply filters").performScrollTo().performClick()
    compose.onNodeWithText("Improve search results").assertDoesNotExist()
    click("Filters")
    click("Studio")
    click("Laptop")
    compose.onNodeWithText("Apply filters").performScrollTo().performClick()
    compose.onNodeWithText("Review search").assertDoesNotExist()
    compose.onNodeWithText("Improve search results").assertExists()
    assertEquals(listOf("open", "merged", "closed", "all"), rig.host.requestsFor(list).map { it.payload.getValue("state").jsonPrimitive.content })
  }

  @Test fun continuationKeepsRowsAndFailedRefreshMarksThemStaleUntilACompleteEmptyResult() {
    val second = entry.replace("12", "19").replace("Improve search results", "Older change").replace("passing", "failing")
    rig.host.onCall(list) { if ("cursors" in it.payload) page(second) else page(entry, """{"garden":"next"}""") }
    show()
    rig.waitFor("Load more")
    click("Load more")
    rig.waitFor { compose.onAllNodesWithContentDescription("Failing").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText("Improve search results").assertExists()
    compose.onNodeWithText("Load more").assertDoesNotExist()
    assertEquals("""{"garden":"next"}""", rig.host.requestsFor(list).last().payload["cursors"].toString())
    rig.host.onCall(list) { success("{}") }
    refresh()
    rig.waitFor("2 sources unavailable")
    compose.onNodeWithContentDescription("Retry unavailable sources").assertExists()
    compose.onAllNodesWithText("Out of date").onFirst().assertExists()
    compose.onNodeWithText("Older change").assertExists()
    rig.host.onCall(list) { page("") }
    refresh()
    rig.waitFor("No matches in available sources")
    compose.onNodeWithText("Older change").assertDoesNotExist()
  }

  @Test fun unavailableProviderDoesNotClaimTheRepositoryIsEmpty() {
    rig.host.onCall(list) { page("", providers = """[{"host":"forge.example","configured":false}]""") }
    show()
    rig.waitFor("Pull requests unavailable")
    compose.onNodeWithText("No pull requests").assertDoesNotExist()
    compose.onNodeWithText("Retry").assertDoesNotExist()
    click("Source details")
    rig.waitFor("Laptop · forge.example")
  }

  @Test fun unavailableProviderLeavesOtherRepositoriesAndPaginationUsable() {
    val providers = """[{"host":"github.com","configured":true},{"host":"forge.example","configured":false}]"""
    rig.host.onCall(list) {
      if ("cursors" in it.payload) page(entry.replace("12", "14"), providers = providers)
      else page(entry, """{"garden":"next"}""", providers)
    }
    show()
    rig.waitFor("Load more")
    compose.onNodeWithText("2 sources unavailable").assertExists()
    compose.onNodeWithText("Retry").assertDoesNotExist()
    compose.onNodeWithText("#12").assertExists()
    click("Load more")
    rig.waitFor("#14")
    compose.onNodeWithText("Load more").assertDoesNotExist()
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun exactRepositoryScopeIncludesHostAndPreservesIndependentSearch() {
    val tools = entry.replace("garden/mobile", "garden/mobile-tools").replace("Improve search results", "Search tools")
    val mirror = entry.replace("github.com", "forge.example").replace("Improve search results", "Search mirror")
    rig.host.onCall(list) { page("$entry,$tools,$mirror") }
    show()
    rig.waitFor("Improve search results")
    click("Filters")
    compose.onNodeWithContentDescription("Filter by repository").performClick()
    compose.onNodeWithText("github.com/garden/mobile").assertIsDisplayed().performClick()
    compose.onNodeWithContentDescription("Clear repository filter").assertIsDisplayed()
    compose.onNodeWithText("Apply filters").performScrollTo().performClick()
    compose.onNodeWithText("Improve search results").assertExists()
    compose.onNodeWithText("Search tools").assertDoesNotExist()
    compose.onNodeWithText("Search mirror").assertDoesNotExist()
    compose.onNodeWithContentDescription("Search pull requests").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("mirror")
    compose.onNodeWithText("No matches in available sources").assertExists()
    click("Filters")
    compose.onNodeWithContentDescription("Clear repository filter").performClick()
    compose.onNodeWithText("Apply filters").performScrollTo().performClick()
    compose.onNodeWithText("Search mirror").assertExists()
    compose.onNodeWithText("Improve search results").assertDoesNotExist()
    compose.onNodeWithContentDescription("Clear search").performClick()
    scroll("Search tools")
    assertEquals(1, rig.host.requestsFor(list).size)
  }

  @Test fun threadedAndStandaloneCommentsAppearOnceEvenAfterLoadingReplies() {
    details()
    rig.host.onCall("pullRequests.activity") {
      success("""{"comments":[{"id":"1","body":"Standalone"},{"id":"2","body":"Inline"},{"id":"3","body":"Reply"}],
        "commentCount":3,"commentsTruncated":false,"commits":[],"reviewThreads":[{"id":"inline","path":"Search.kt",
        "line":7,"comments":[{"id":"2","body":"Inline"}],"commentCount":2,"nextCommentsCursor":"more"}]}""")
    }
    show(comments = ThreadComments { _, _, _ ->
      val page = PullRequestCodec.activity("""{"comments":[{"id":"3","body":"Reply"}],"commentCount":1,
        "commentsTruncated":false,"reviewThreads":[],"commits":[]}""")
      CommentPage(page.comments, null)
    })
    open()
    click("Discussion")
    rig.waitFor("Inline")
    rig.waitFor("Standalone")
    rig.waitFor("Reply")
    fun heading() = compose.onNodeWithText("Search.kt:7 · Unresolved").fetchSemanticsNode().boundsInRoot
    assertTrue(compose.onNodeWithText("Inline").fetchSemanticsNode().boundsInRoot.top >= heading().bottom)
    click("Load more replies")
    rig.waitFor { !rig.shows("Load more replies") && rig.shows("Reply") }
    listOf("Standalone", "Inline", "Reply").forEach { compose.onAllNodesWithText(it).assertCountEquals(1) }
    assertTrue(compose.onNodeWithText("Reply").fetchSemanticsNode().boundsInRoot.top >= heading().bottom)
  }

  @Test fun mergedChecksMoveThePullRequestOutOfOpenOnBack() {
    details()
    rig.host.onCall("pullRequests.checks") { success("""{"state":"merged","checks":[]}""") }
    show()
    open()
    scroll("Android build")
    compose.onNodeWithContentDescription("Refresh checks").performClick()
    rig.waitFor("No checks reported")
    compose.onNodeWithContentDescription("Back").performClick()
    compose.onNodeWithText("Improve search results").assertDoesNotExist()
    rig.host.onCall(list) { page(entry.replace("open", "merged")) }
    filter("Merged")
    rig.waitFor("Improve search results")
    rig.host.onCall(list) { page("") }
    filter("Needs review")
    rig.waitFor("No matches in available sources")
    compose.onNodeWithText("Improve search results").assertDoesNotExist()
  }

  @Test fun missingCommentsDoNotCountAsAnEmptyDiscussion() {
    details()
    rig.host.onCall("pullRequests.activity") {
      success("""{"comments":[],"commentCount":1,"commentsTruncated":false,"commits":[],"reviewThreads":[]}""")
    }
    show()
    open()
    click("Discussion")
    rig.waitFor("Some comments weren’t returned by this computer.")
    compose.onNodeWithText("No discussion yet").assertDoesNotExist()
  }

  @Test fun refreshCancelsAnOutstandingReplyRead() {
    details()
    val cancelled = CompletableDeferred<Unit>()
    show(comments = ThreadComments { _, _, _ ->
      try {
        awaitCancellation()
      } finally {
        cancelled.complete(Unit)
      }
    })
    open()
    click("Discussion")
    rig.waitFor("Load more replies")
    click("Load more replies")
    rig.waitFor("Loading replies…")
    compose.onNodeWithContentDescription("More").performClick()
    click("Refresh pull request")
    rig.waitFor { rig.host.requestsFor("pullRequests.activity").size == 2 && rig.shows("Ready for review") }
    assertTrue(cancelled.isCompleted)
    compose.onNodeWithText("Load more replies").assertExists()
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
    scroll("Checks completed")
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
    val header = compose.onNodeWithText("Search.kt")
    header.assert(hasStateDescription("Expanded")).performClick()
    header.assert(hasStateDescription("Collapsed"))
    compose.onNodeWithText("Load file").assertDoesNotExist()
    header.performClick()
    compose.onNodeWithContentDescription("Load file Search.kt").performClick()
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

  private fun writable(head: () -> String = { "reviewed" }) {
    rig.world.scopes += " source-control:write"
    details()
    rig.host.onCall("pullRequests.detail") {
      success(entry.dropLast(1) + ""","body":"Search by repository","workspaceRoot":"/project","headSha":"${head()}","viewer":"sam","checks":[],
        "mergeCapabilities":{"merge":true,"squash":true,"rebase":true},
        "capabilities":{"diff":true,"viewedFiles":"host","labels":true,"reviewers":{"request":true,"listCandidates":true},"actions":["merge","close"],"mergeMethods":["merge","squash","rebase"],
          "review":{"inlineComment":true,"verdicts":["comment","approve","request-changes"]}},
        "viewerPermissions":{"requestReviewers":true,"labels":true,"actions":["merge","close"],"comment":true,"verdicts":["comment","approve","request-changes"]}}""")
    }
    rig.host.onCall("pullRequests.filesViewed") { success("""{"files":[],"truncated":false}""") }
    for (method in listOf("runAction", "submitReview", "setFilesViewed", "setLabels", "requestReviewers")) {
      rig.host.onCall("pullRequests.$method") { success("null") }
    }
  }

  private fun openDiff() {
    writable()
    show(diff = PullRequestDiffTransport { """{"patch":"diff --git a/Search.kt b/Search.kt\n@@ -7 +7 @@\n-old\n+new\n"}""" })
    open()
    click("Files")
    rig.waitFor { compose.onAllNodesWithContentDescription("New line 7").fetchSemanticsNodes().isNotEmpty() }
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun lineDraftCanBeEditedRemovedAndSentWithTheSelectedVerdict() {
    openDiff()
    rig.waitFor("Handle empty input")
    val line = compose.onNodeWithContentDescription("New line 7")
    val field = compose.onNodeWithContentDescription("Inline comment")
    line.performClick()
    field.performTextInput("First")
    click("Save draft")
    line.performClick()
    field.assertTextContains("First").performTextReplacement("Cover empty input")
    click("Save draft")
    compose.onNodeWithContentDescription("Old line 7").performClick()
    field.performTextInput("Temporary")
    click("Save draft")
    click("Draft · Old · Temporary")
    click("Remove draft")
    click("Review (1)")
    click("Request changes")
    compose.onNodeWithText("Submit review").performScrollTo().performClick()
    rig.waitFor { compose.runOnIdle { store.state.value.selected?.sent == 1 } }
    val review = rig.host.requestsFor("pullRequests.submitReview").single().payload
    assertEquals("\"request-changes\"", review["verdict"].toString())
    assertEquals("\"reviewed\"", review["expectedHeadSha"].toString())
    assertEquals("\"account\"", review["expectedAccountId"].toString())
    assertEquals(Json.parseToJsonElement("""[{"path":"Search.kt","position":{"kind":"added","newLine":7},"body":"Cover empty input"}]"""),
      review["comments"])
    assertTrue(store.state.value.selected!!.inlineComments.isEmpty())
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun viewedControlTogglesWithoutFoldingTheFile() {
    openDiff()
    for (verb in listOf("viewed", "unviewed")) {
      val label = "Mark Search.kt $verb"
      rig.waitFor { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
      compose.onNodeWithContentDescription(label).performClick()
    }
    rig.waitFor { compose.onAllNodesWithContentDescription("Mark Search.kt viewed").fetchSemanticsNodes().isNotEmpty() }
    assertEquals(listOf(true, false).map { """[{"path":"Search.kt","viewed":$it}]""" },
      rig.host.requestsFor("pullRequests.setFilesViewed").map { it.payload["files"].toString() })
    compose.onNodeWithContentDescription("New line 7").assertExists()
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun mergeRequiresConfirmationAndRefusesANewHeadUntilReviewedAgain() {
    val head = java.util.concurrent.atomic.AtomicReference("first")
    writable { head.get() }
    show(dark = true)
    open()
    fun chooseMerge() {
      compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("Merge method"))
      compose.onNodeWithContentDescription("Merge method").assertWidthIsEqualTo(44.dp).performClick()
      click("Rebase")
      compose.onNodeWithText("Confirm merge pull request").assertDoesNotExist()
      click("Rebase and merge")
      compose.onNodeWithText("Rebase into main. This cannot be undone.").assertExists()
      compose.onNodeWithText("garden/mobile #12").assertExists()
      assertTrue(rig.host.requestsFor("pullRequests.runAction").isEmpty())
    }
    chooseMerge()
    compose.onNodeWithContentDescription("Close").performClick()
    chooseMerge()
    head.set("second")
    click("Confirm merge pull request")
    rig.waitFor(PullRequestProblem.Stale.words())
    assertTrue(rig.host.requestsFor("pullRequests.runAction").isEmpty())
    click("Refresh")
    rig.waitFor { compose.runOnIdle { store.state.value.selected?.detail?.headSha == "second" } }
    chooseMerge()
    click("Confirm merge pull request")
    rig.waitFor { compose.runOnIdle { store.state.value.selected?.sent == 1 } }
    val payload = rig.host.requestsFor("pullRequests.runAction").single().payload
    assertEquals("\"second\"", payload["expectedHeadSha"].toString())
    assertEquals("\"rebase\"", payload["mergeMethod"].toString())
    assertEquals("\"account\"", payload["expectedAccountId"].toString())
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun reviewHubOpensAnEditableDraftInThePullCheckout() {
    writable()
    rig.host.onCall("pullRequests.routing") { success("""{"accountId":"account","host":"github.com","viewer":"sam"}""") }
    rig.host.onCall("pullRequests.detail") {
      success(entry.dropLast(1) + ""","body":"Search by repository","workspaceRoot":"/work/project-site","checks":[]}""")
    }
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("PRs").performClick()
    rig.waitFor("Views")
    open()
    scroll("Work on this in a thread")
    click("Work on this in a thread")
    compose.onNodeWithContentDescription("Prompt").performTextReplacement("Inspect search tests")
    click("Continue")
    rig.waitFor("New thread")
    rig.waitFor("Marketing site")
    compose.onNode(hasSetTextAction() and hasText("Inspect search tests")).performTextReplacement("Review before sending")
    assertTrue(rig.committed().isEmpty())
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun preparingAPullDraftPrefersItsProjectAndLeavesFutureDraftsAlone() {
    val env = rig.pair().environmentId
    val original = ProjectPick.Existing(ProjectId("project-site"))
    val initial = rig.core.newThread()
    initial.pickProject(original)
    initial.close()
    val ref = PullRequestRef(env, ProjectId("project-app"), PullRequestKey("github.com", "garden/mobile", 12))
    rig.core.prepareDraft("review", DeepLink.NewChat("Check tests"), ref, "/work/project-site")
    val review = rig.core.newThread("review")
    assertEquals(ProjectPick.Existing(ref.projectId), review.model.value.project)
    review.leave()
    val next = rig.core.newThread()
    assertEquals(original, next.model.value.project)
    next.close()
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun agentPromptKeepsTheSelectedProjectAndAllowsEditsBeforeHandoff() {
    writable()
    var result: Triple<EnvironmentId, String?, String>? = null
    show(agent = { env, path, text -> result = Triple(env.environment, path, text) })
    open()
    click("Work on this in a thread")
    val prompt = compose.onNodeWithContentDescription("Prompt")
    for (text in listOf("garden/mobile #12", "Improve search results", "https://github.com/garden/mobile/pull/12", "search", "main")) {
      prompt.assertTextContains(text, substring = true)
    }
    prompt.performTextReplacement("a".repeat(8_001))
    prompt.assertTextEquals("a".repeat(8_000))
    prompt.performTextReplacement("Inspect search tests")
    assertNull(result)
    click("Continue")
    assertEquals(Triple(store.state.value.selected!!.ref.environment, "/project", "Inspect search tests"), result)
  }

  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  @Test fun labelAndReviewerSheetsConfirmTheSelectedCandidate() {
    writable()
    rig.host.onCall("pullRequests.labelCandidates") {
      success("""{"candidates":[{"name":"urgent","isApplied":true}],"truncated":false}""")
    }
    rig.host.onCall("pullRequests.reviewerCandidates") {
      success("""{"candidates":[{"id":"u1","login":"jo","kind":"user","isRequested":false}],"truncated":false}""")
    }
    show()
    open()
    fun change(menu: String, option: String, method: String) {
      compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
      compose.onNodeWithContentDescription("Manage PR").performClick()
      compose.onNodeWithText(menu).performScrollTo().performClick()
      rig.waitFor(option)
      compose.onNodeWithContentDescription("Close").performClick()
      compose.onNodeWithText(menu).performScrollTo().performClick()
      rig.waitFor(option)
      click(option)
      assertTrue(rig.host.requestsFor(method).isEmpty())
      click("Confirm")
      rig.waitFor { compose.runOnIdle { !store.state.value.selected!!.writing } && rig.host.requestsFor(method).size == 1 }
      assertEquals("\"account\"", rig.host.requestsFor(method).single().payload["expectedAccountId"].toString())
    }
    change("Edit labels", "✓ urgent", "pullRequests.setLabels")
    change("Edit reviewers", "@jo", "pullRequests.requestReviewers")
  }
}
