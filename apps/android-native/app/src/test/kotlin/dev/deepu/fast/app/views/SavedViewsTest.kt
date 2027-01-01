package dev.deepu.fast.app.views

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.views.ViewScope
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavedViewsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val pull = PullSearch("fix", PullStatus.NeedsReview, EnvironmentId("home"), "garden/mobile",
    PullFilters(PullInvolvement.Reviewer, true, ChecksState.Failing, "urgent"))
  private val issue = IssueFilter(null, IssueScope("github", "github.com", "garden/mobile"), "fix",
    EnvironmentId("home"), ProjectId("android"), setOf("bug", "ui"), "jo", Involvement.Assigned, IssueSort.Comments)

  @Test fun noPreferencesAccessBeforeFrameAndEarlyEditsReplayOverBothLists() = runBlocking {
    val main = Thread.currentThread()
    val accesses = CopyOnWriteArrayList<Thread>()
    val context = object : ContextWrapper(compose.activity.applicationContext) {
      override fun getApplicationContext() = this
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        accesses += Thread.currentThread()
        val storage = super.getSharedPreferences(name, mode)
        return object : SharedPreferences by storage {
          override fun getAll(): MutableMap<String, *> {
            accesses += Thread.currentThread()
            return storage.all
          }

          override fun edit(): SharedPreferences.Editor {
            accesses += Thread.currentThread()
            return storage.edit()
          }
        }
      }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    suspend fun drain() {
      scope.coroutineContext.job.children.toList().joinAll()
      scope.coroutineContext.job.children.toList().joinAll()
    }
    try {
      val seed = SavedViewsPrefs(context, scope, CompletableDeferred(Unit))
      seed.save("p", "Work", ViewScope.PullRequest(pull))
      seed.save("old", "Work", ViewScope.Issue(IssueFilter()))
      drain()
      assertTrue(accesses.isNotEmpty() && accesses.none { it === main })
      accesses.clear()
      val frame = CompletableDeferred<Unit>()
      val prefs = SavedViewsPrefs(context, scope, frame)
      prefs.save("i", "Work", ViewScope.Issue(issue))
      prefs.rename(prefs.state.value.views.single(), "Today")
      prefs.save("tmp", "Later", ViewScope.Issue(issue))
      prefs.update { it.delete("tmp") }
      assertTrue(accesses.isEmpty())
      frame.complete(Unit)
      drain()
      assertEquals(listOf("p", "old", "i"), prefs.state.value.views.map { it.id })
      val restored = SavedViewsPrefs(context, scope, frame)
      drain()
      val views = restored.state.value.views
      assertEquals(prefs.state.value.views, views)
      assertEquals(ViewScope.PullRequest(pull), views.first().scope)
      assertEquals(ViewScope.Issue(issue), views.last().scope)
      assertEquals("Today", views.last().name)
      assertTrue(accesses.isNotEmpty() && accesses.none { it === main })
    } finally {
      scope.cancel()
    }
  }

  @Test fun restoresOnlyBoundedValidViewsAndRejectsOversizeWrites() {
    fun entry(i: Int) = JSONObject().apply {
      put("id", "$i")
      put("name", "View $i")
      put("list", "pullRequest")
      put("query", "  fix  ")
      put("label", " bug ")
      put("status", PullStatus.Open.name)
      put("drafts", false)
      put("involvement", PullInvolvement.All.name)
    }
    val entries = JSONArray(List(65, ::entry))
    assertEquals(64, decode(entries.toString()).views.size)
    val invalid = JSONArray().apply {
      put(entry(1).put("query", "x".repeat(201)))
      put(entry(2).put("label", "   "))
      put(entry(3).put("label", "x".repeat(201)))
      put(entry(4).put("list", "issue").put("labels", JSONArray()).put("sort", "Updated").put("assignee", "x".repeat(201)))
      put(entry(5).put("list", "issue").put("labels", JSONArray()).put("sort", "Updated").put("assignee", " "))
      put(entry(6))
      put(entry(6).put("name", "Duplicate id"))
      put(entry(7).put("name", "view 6"))
    }
    val restored = decode(invalid.toString()).views.single().scope as ViewScope.PullRequest
    assertEquals("fix", restored.filter.text)
    assertEquals("bug", restored.filter.filters.label)
    val huge = "界".repeat(22000)
    assertTrue(decode(JSONArray().put(entry(1).put("repository", huge)).toString()).views.isEmpty())
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    try {
      val prefs = SavedViewsPrefs(compose.activity, scope, CompletableDeferred())
      assertFalse(prefs.save("x", "Large", ViewScope.PullRequest(pull.copy(repository = huge))))
      assertFalse(prefs.save("y", "Invalid", ViewScope.Issue(issue.copy(assignee = "x".repeat(201)))))
      repeat(64) { assertTrue(prefs.save("$it", "View $it", ViewScope.Issue(IssueFilter()))) }
      assertFalse(prefs.save("extra", "Extra", ViewScope.PullRequest(pull)))
      assertEquals(64, prefs.state.value.views.size)
    } finally {
      scope.cancel()
    }
  }

  @Test fun managingAnotherViewLeavesTheModifiedSelectionAlone() {
    var current by mutableStateOf(pull)
    compose.setContent { FastThemeProvider(true) { SavedViewsBar(current, { current = it }) } }
    fun click(text: String) = compose.onNodeWithText(text).performClick()
    fun save(name: String) {
      click("＋ Save view")
      compose.onNodeWithContentDescription("View name").performTextReplacement(name)
      click("Save")
    }
    save("One")
    compose.runOnIdle { current = PullSearch() }
    save("Two")
    compose.onNodeWithText("One").performTouchInput { longClick() }
    compose.onNodeWithText("Update saved view").assertDoesNotExist()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Two").assertIsSelected()
    compose.runOnIdle { current = current.copy(text = "draft") }
    compose.onNodeWithText("One").performTouchInput { longClick() }
    compose.onNodeWithText("Update saved view").assertDoesNotExist()
    click("Rename view")
    compose.onNodeWithContentDescription("View name").performTextReplacement("New")
    click("Save")
    compose.onNodeWithText("Two *").assertIsDisplayed()
    compose.onNodeWithText("New").performTouchInput { longClick() }
    click("Delete view")
    click("Delete")
    compose.onNodeWithText("Two *").assertIsDisplayed()
    compose.onNodeWithContentDescription("Manage saved view").performClick()
    compose.onNodeWithText("Update saved view").assertIsDisplayed()
    compose.runOnIdle { assertEquals("draft", current.text) }
  }

  @Test fun pullRequestViewsApplyUpdateRenameAndDeleteIndependently() {
    var current by mutableStateOf(pull)
    var issues by mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(false) {
        if (issues) SavedViewsBar(issue, {}) else SavedViewsBar(current, { current = it })
      }
    }
    fun click(text: String) = compose.onNodeWithText(text).performClick()
    fun manage() = compose.onNodeWithContentDescription("Manage saved view").performClick()
    fun name(value: String) = compose.onNodeWithContentDescription("View name").performTextReplacement(value)
    click("＋ Save view")
    name("Work")
    click("Save")
    compose.onNodeWithText("Work").assertIsSelected()
    compose.runOnIdle { current = PullSearch() }
    click("Work *")
    compose.runOnIdle {
      assertEquals(pull, current)
      current = current.copy(status = PullStatus.Merged)
    }
    manage()
    click("Update saved view")
    compose.onNodeWithText("Work").assertIsSelected()
    manage()
    click("Rename view")
    name("Merged")
    click("Save")
    compose.runOnIdle { issues = true }
    compose.onNodeWithText("Merged").assertDoesNotExist()
    compose.runOnIdle { issues = false; current = pull }
    click("Merged")
    compose.runOnIdle { assertEquals(PullStatus.Merged, current.status) }
    manage()
    click("Delete view")
    click("Delete")
    compose.onNodeWithText("Merged").assertDoesNotExist()
  }
}
