package dev.deepu.fast.app.issues

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.runtime.LinkStatus
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.*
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
class IssuesScreenTest {
  private val compose = createAndroidComposeRule<ComponentActivity>(StandardTestDispatcher())
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val open = """{"name":"Open","category":"open"}"""
  private val closed = """{"name":"Completed","category":"closed","closeReason":"completed"}"""
  private val title = "Keep search results when switching projects"
  @Volatile private var entry = """"tracker":"github","host":"github.com","scope":"garden/mobile","key":"17","displayKey":"#17",
    "projectId":"p","projectTitle":"Mobile","title":"$title","url":"https://github.com/garden/mobile/issues/17",
    "author":{"login":"alex"},"state":$open,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-02T00:00:00Z",
    "closedAt":null,"labels":[{"name":"bug","color":"bb1122"}],"assignees":[{"login":"jo"}],"commentCount":1"""
  private val tools = entry.replace("garden/mobile", "garden/mobile-tools").replace(title, "Improve setup instructions").replace("17", "18")
  private val other = entry.replace("github.com", "code.example").replace(title, "Sync labels across workspaces").replace("17", "23")
  private val done = entry.replace("17", "24").replace(title, "Fix stale badges").replace(open, closed)
  @Volatile private var comments = """{"id":"c","body":"I can reproduce this.","author":{"login":"jo"},"createdAt":"2026-01-03T00:00:00Z"}"""
  @Volatile private var description = "Returning to a project clears the last search. Keep the query and scroll position."
  private var thread: ThreadRef? = null
  private var pull: IssueReference? = null

  private fun answer(json: String) = Reply.Success(Json.parseToJsonElement(json))
  private fun page(rows: String) = answer("""{"entries":[$rows],"viewers":{},"nextCursors":{},"trackers":[],"errors":[]}""")
  private fun show(dark: Boolean = false, extra: String = "", restoration: StateRestorationTester? = null) {
    rig.host.latencyMs = 0
    rig.world.scopes += " source-control:write"
    rig.host.onCall("issues.list") { page("{$entry},{$tools},{$other},{$done}$extra") }
    rig.host.onCall("issues.detail") {
      answer("""{$entry,"body":"$description",
        "writable":true,"commentAudiences":true,"states":[$open,$closed],"viewer":"alex","capabilities":{"comment":true,"labels":true,"assignees":true,"edit":true},
        "viewerPermissions":{"setState":true,"edit":true,"labels":true,"assignees":true,"comment":true},
        "comments":[$comments],"commentsCursor":"past","events":[],"linkedPullRequests":[{"repository":"garden/mobile","number":34,
        "title":"Restore scroll position","url":"https://github.com/garden/mobile/pull/34","isDraft":false,"closesIssue":true,"state":"open"}]}""")
    }
    rig.host.onCall("issues.linkedThreads") {
      answer("""{"threads":[{"id":"t","projectId":"p","title":"Investigate search","archivedAt":null,"settled":false}]}""")
    }
    rig.host.onCall("issues.comments") {
      answer("""{"comments":[{"id":"old","body":"First report","createdAt":"2026-01-01T00:00:00Z"}],"nextCursor":null}""")
    }
    rig.host.onCall("issues.candidates") {
      answer("""{"assignees":[{"login":"JO","id":"user-1"},{"login":"sara","id":"user-2"}],"labels":[{"name":"feature","color":null}],"truncated":false}""")
    }
    rig.host.onCall("issues.update") {
      it.payload["title"]?.let { value -> entry = entry.replace(title, value.jsonPrimitive.content) }
      if ("labels" in it.payload) entry = entry.replace("bug", "feature")
      if ("assignees" in it.payload) entry = entry.replace("jo", "sara")
      answer("null")
    }
    rig.host.onCall("issues.setState") {
      entry = if (it.payload["state"] == JsonPrimitive("Open")) entry.replace(closed, open) else entry.replace(open, closed)
      answer("null")
    }
    rig.host.onCall("issues.comment") {
      comments += """,{"id":"new","author":{"login":"alex"},"body":${it.payload["body"]},"createdAt":"2026-01-04T00:00:00Z"}"""
      answer("null")
    }
    rig.pair()
    val computer = rig.core.environments.value.single().copy(label = "Studio", link = LinkStatus.Online)
    val content: @Composable () -> Unit = {
      FastThemeProvider(dark) {
        IssuesScreen(rememberIssuesStore(rig.core), listOf(computer), { _, ref -> pull = ref }, { thread = it })
      }
    }
    if (restoration == null) compose.setContent(content) else restoration.setContent(content)
    rig.waitFor(title)
  }

  private fun click(text: String) = compose.onNodeWithText(text).performClick()
  private fun button(label: String) = compose.onNodeWithContentDescription(label)
  private fun scroll(text: String) = compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
  private fun select(text: String) = compose.onNode(hasText(text) and isSelectable()).performScrollTo().performClick()
  private fun openDetail() {
    click(title)
    rig.waitFor("Edit issue")
    rig.waitFor { rig.shows("Returning to a project", true) }
  }

  @Test fun applyCombinedFiltersSaveAndRestoreTheIssueView() {
    show()
    select("Filters")
    click("Assigned")
    click("Assignee")
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Assigned").assertIsSelected()
    click("Labels")
    select("bug")
    click("Done")
    click("Assignee")
    click("@jo")
    click("Comments")
    click("Apply filters")
    rig.waitFor { rig.host.requestsFor("issues.list").size == 2 }
    val request = rig.host.requestsFor("issues.list").last().payload
    assertEquals(JsonPrimitive("assigned"), request["involvement"])
    assertEquals(JsonPrimitive("jo"), request["assignee"])
    assertEquals("""["bug"]""", request["labels"].toString())
    assertFalse("sort" in request)
    rig.waitFor(title)
    click("Views")
    click("＋ Save view")
    button("View name").performTextInput("My bugs")
    click("Save")
    compose.onNodeWithText("My bugs").assertIsSelected()
    capture("saved-view")
    compose.onNodeWithContentDescription("Close").performClick()
    select("Filters · 4")
    click("Reset")
    click("Apply filters")
    rig.waitFor { rig.host.requestsFor("issues.list").size == 3 }
    click("Views")
    click("My bugs *")
    rig.waitFor { rig.host.requestsFor("issues.list").size == 4 }
    assertEquals(request, rig.host.requestsFor("issues.list").last().payload)
    compose.onNodeWithText("My bugs").assertIsSelected()
    compose.onNodeWithContentDescription("Close").performClick()
    select("Filters · 4")
    compose.onNodeWithText("Comments").assertIsSelected()
    compose.onNodeWithText("Assignee · @jo").assertIsDisplayed()
    compose.onNodeWithText("Labels · bug").assertIsDisplayed()
  }

  @Test fun pickerIncludesShellProjectsMissingFromTheIssueList() {
    show()
    select("Filters")
    button("Filter by project or computer").performClick()
    compose.onNodeWithText("Mobile").assertExists()
    click("Android app")
    click("Apply filters")
    compose.onNodeWithText("No matches").assertExists()
    select("Filters · 1")
    click("Clear project filter")
    click("Apply filters")
    compose.onNodeWithText(title).assertExists()
  }

  @Test fun jiraDisplayNameInTheLoginFieldDoesNotSelectAnotherAccount() {
    checkDisplayNameCollision("jira")
  }

  @Test fun azureDisplayNameInTheLoginFieldDoesNotSelectAnotherAccount() {
    checkDisplayNameCollision("azure-devops")
  }

  private fun checkDisplayNameCollision(tracker: String) {
    entry = entry.replace(""""tracker":"github"""", """"tracker":"$tracker"""")
      .replace("""{"login":"jo"}""", """{"login":"Jo Lee","name":"Jo Lee"}""")
    show()
    rig.host.onCall("issues.candidates") {
      answer("""{"assignees":[{"login":"JO LEE","name":"JO LEE","id":"other"},
        {"login":"different","id":"Jo Lee"}],"labels":[],"truncated":false}""")
    }
    openDetail()
    click("Assignees")
    rig.waitFor("@JO LEE")
    compose.onNode(hasText("@different") and isSelectable()).assertIsNotSelected()
    compose.onNode(hasText("@JO LEE") and isSelectable()).assertIsNotSelected()
    compose.onNode(hasText("@Jo Lee") and isSelectable()).assertIsSelected()
    click("@different")
    click("Save changes")
    rig.waitFor { rig.host.requestsFor("issues.update").isNotEmpty() }
    assertEquals("""["Jo Lee"]""", rig.host.requestsFor("issues.update").single().payload["assignees"].toString())
  }

  @Test fun sameNamedAssigneesKeepTheirExactAccountIds() {
    entry = entry.replace("""{"login":"jo"}""", """{"login":"jo","name":"Jo Lee","id":"original"}""")
    show()
    rig.host.onCall("issues.candidates") {
      answer("""{"assignees":[{"login":"renamed","name":"Jo Lee","id":"original"},
        {"login":"jo","name":"Jo Lee","id":"other"},{"login":"sara","id":"new"}],"labels":[],"truncated":false}""")
    }
    openDetail()
    click("Assignees")
    rig.waitFor("@sara")
    compose.onNode(hasText("@renamed") and isSelectable()).assertIsSelected()
    compose.onNode(hasText("@jo") and isSelectable()).assertIsNotSelected()
    click("@sara")
    click("Save changes")
    rig.waitFor { rig.host.requestsFor("issues.update").isNotEmpty() }
    assertEquals("""["original","new"]""", rig.host.requestsFor("issues.update").single().payload["assignees"].toString())
  }

  @Test fun projectSelectionIncludesAllBindingsButExcludesOtherProjectsOnTheSameRepo() {
    val shared = entry.replace("\"p\"", "\"web\"").replace("Mobile", "Web").replace("17", "19").replace(title, "Web issue")
    show(extra = ",{$shared}")
    select("Filters")
    button("Filter by project or computer").performClick()
    click("Mobile")
    click("Apply filters")
    compose.onNodeWithText(title).assertExists()
    compose.onNodeWithText("Improve setup instructions").assertExists()
    button("Search issues").performClick()
    button("Search issues").performTextInput("Web")
    compose.onNodeWithText("No matches").assertExists()
    select("Filters · 1")
    click("Clear project filter")
    click("Apply filters")
    compose.onNodeWithText("Web issue").assertExists()
  }

  @Test fun filtersStayIndependentAndSearchDoesNotReadAgain() {
    show()
    click("Open")
    compose.onNode(hasText("All") and isSelectable()).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    select("Closed")
    compose.onNodeWithText("Fix stale badges").assertIsDisplayed()
    click("Closed")
    select("Open")
    select("Filters")
    button("Filter by project or computer").performClick()
    click("github.com/garden/mobile")
    click("Apply filters")
    compose.onNodeWithText("Improve setup instructions").assertDoesNotExist()
    compose.onNodeWithText("Sync labels across workspaces").assertDoesNotExist()
    button("Search issues").performClick()
    button("Search issues").performTextInput("setup")
    compose.onNodeWithText("No matches").assertExists()
    select("Filters · 1")
    click("Clear project filter")
    click("Apply filters")
    compose.onNodeWithText("Improve setup instructions").assertExists()
    assertEquals(1, rig.host.requestsFor("issues.list").size)
    select("Filters")
    click("Assigned")
    click("Apply filters")
    rig.waitFor { rig.host.requestsFor("issues.list").size == 2 }
    assertEquals(JsonPrimitive("assigned"), rig.host.requestsFor("issues.list").last().payload["involvement"])
  }

  @Test fun failedRefreshKeepsRowsAndEmptyResponseClearsThem() {
    show()
    rig.host.onCall("issues.list") { answer("{}") }
    button("Refresh issues").performClick()
    rig.waitFor("Studio · Couldn’t read the response")
    compose.onNodeWithText(title).assertExists()
    rig.host.onCall("issues.list") { page("") }
    button("Refresh issues").performClick()
    rig.waitFor("No issues")
    compose.onNodeWithText(title).assertDoesNotExist()
  }

  private fun awaitRefreshedDraft() {
    rig.waitFor { rig.host.requestsFor("issues.detail").any { it.payload["refresh"] == JsonPrimitive(true) } }
    rig.waitFor { compose.onAllNodes(hasText("Save changes") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
  }

  @Test fun titleDraftSurvivesRecreationAndNeverOverwritesAnotherUsersDescription() {
    val restoration = StateRestorationTester(compose)
    show(restoration = restoration)
    openDetail()
    click("Edit issue")
    button("Title").performTextReplacement("Draft title")
    button("Title").assert(hasText("Draft title"))
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    description = "Updated by another user"
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    awaitRefreshedDraft()
    button("Title").assert(hasText("Draft title"))
    button("Description").assert(hasText(description))
    description = "Updated again during recreation"
    restoration.emulateSavedInstanceStateRestore()
    rig.waitFor("Save changes")
    button("Title").assert(hasText("Draft title"))
    button("Description").assert(hasText(description))
    click("Save changes")
    rig.waitFor { rig.host.requestsFor("issues.update").isNotEmpty() }
    val payload = rig.host.requestsFor("issues.update").single().payload
    assertEquals(JsonPrimitive("Draft title"), payload["title"])
    assertFalse("body" in payload)
  }

  @Test fun descriptionDraftFollowsTheServerTitleAfterBackgroundRefresh() = saveDescriptionAfterRename(false)

  @Test fun trailingTitleSpaceDoesNotOverwriteARemoteRename() = saveDescriptionAfterRename(true)

  private fun saveDescriptionAfterRename(addSpace: Boolean) {
    show()
    openDetail()
    click("Edit issue")
    if (addSpace) {
      button("Title").performTextReplacement("$title ")
      compose.onNodeWithText("Save changes").assertIsNotEnabled()
    }
    button("Description").performTextReplacement("")
    button("Description").assert(hasText(""))
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    entry = entry.replace(title, "Renamed on desktop")
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    awaitRefreshedDraft()
    button("Title").assert(hasText("Renamed on desktop"))
    button("Description").assert(hasText(""))
    click("Save changes")
    rig.waitFor { rig.host.requestsFor("issues.update").isNotEmpty() }
    val payload = rig.host.requestsFor("issues.update").single().payload
    assertEquals(JsonPrimitive(""), payload["body"])
    assertFalse("title" in payload)
  }

  @Test fun appSwitchAndReconnectKeepTheEditorAndSeparateCommentAudiences() {
    show()
    openDetail()
    fun switchApps(submit: String) {
      val reads = rig.host.requestsFor("issues.detail").size
      compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
      compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
      rig.waitFor { rig.host.requestsFor("issues.detail").size > reads }
      rig.waitFor { compose.onAllNodes(hasText(submit) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }
    click("Edit issue")
    button("Title").performTextReplacement("Draft title")
    button("Description").performTextReplacement("Draft body")
    switchApps("Save changes")
    button("Title").assert(hasText("Draft title"))
    button("Description").assert(hasText("Draft body"))
    compose.onNodeWithContentDescription("Close").performClick()
    click("Add comment")
    button("Write a comment").performTextInput("Private investigation")
    click("Public reply")
    button("Write a comment").assert(hasText(""))
    button("Write a comment").performTextInput("Public answer")
    switchApps("Post comment")
    button("Write a comment").assert(hasText("Public answer"))
    rig.core.network(dev.deepu.fast.core.runtime.NetworkEvent.Unavailable)
    rig.host.killAll()
    rig.waitFor("Reconnecting… Your draft is still here.")
    compose.onNodeWithText("This issue is read-only.").assertDoesNotExist()
    compose.onNodeWithText("Post comment").assertIsNotEnabled()
    rig.core.network(dev.deepu.fast.core.runtime.NetworkEvent.Available)
    rig.waitFor { compose.onAllNodes(hasText("Post comment") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    button("Write a comment").assert(hasText("Public answer"))
    click("Internal note")
    button("Write a comment").assert(hasText("Private investigation"))
    assertTrue(rig.host.requestsFor("issues.comment").isEmpty())
  }

  @Test fun editThenPostAndFollowLinks() {
    show()
    openDetail()
    button("1 comment").assertExists()
    click("Edit issue")
    compose.onNodeWithContentDescription("Close").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    button("Title").performTextReplacement("Preserve search")
    button("Description").performTextReplacement("  Updated")
    click("Save changes")
    rig.waitFor { rig.shows("Preserve search") && !rig.shows("Save changes") && !rig.shows("Loading issue…") }
    assertEquals(JsonPrimitive("  Updated"), rig.host.requestsFor("issues.update").single().payload["body"])
    click("Add comment")
    button("Write a comment").performTextInput("Thanks for reporting")
    click("Post comment")
    rig.waitFor { !rig.shows("Post comment") && !rig.shows("Loading issue…") }
    scroll("Restore scroll position")
    click("Restore scroll position")
    assertEquals(34, pull?.number)
    scroll("Investigate search")
    click("Investigate search")
    assertEquals("t", thread?.threadId?.value)
    scroll("Load older comments")
    click("Load older comments")
    rig.waitFor("First report")
    compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("@alex ·", substring = true))
    rig.waitFor("Thanks for reporting")
    assertEquals(1, rig.host.requestsFor("issues.comment").size)
  }

  @Test fun trackerStateAndWholeSetEditors() {
    show()
    openDetail()
    click("Close issue")
    click("Completed")
    rig.waitFor { rig.shows("Reopen issue") && !rig.shows("Change state") && !rig.shows("Loading issue…") }
    click("Reopen issue")
    compose.onNode(hasText("Open") and isSelectable()).performClick()
    rig.waitFor { rig.shows("Close issue") && !rig.shows("Change state") && !rig.shows("Loading issue…") }
    click("Assignees")
    rig.waitFor("@sara")
    click("@sara")
    click("Save changes")
    rig.waitFor { !rig.shows("Save changes") && !rig.shows("Loading issue…") }
    assertEquals("""["user-1","user-2"]""", rig.host.requestsFor("issues.update").single().payload["assignees"].toString())
    click("Labels")
    rig.waitFor("feature")
    compose.onNode(hasText("bug") and isSelectable()).performClick()
    click("feature")
    click("Save changes")
    rig.waitFor { !rig.shows("Save changes") }
    assertEquals("""["feature"]""", rig.host.requestsFor("issues.update").last().payload["labels"].toString())
  }

  @Test fun light() = render(false)
  @Test fun dark() = render(true)

  private fun render(dark: Boolean) {
    show(dark)
    val theme = if (dark) "dark" else "light"
    capture("list-$theme")
    openDetail()
    compose.onNodeWithText("Labels").assertIsDisplayed()
    capture("detail-$theme")
  }

  private fun capture(name: String) {
    val path = System.getenv("ISSUE_SHOTS") ?: return
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val image = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(image))
      File(path, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
      image.recycle()
    }
  }
}
