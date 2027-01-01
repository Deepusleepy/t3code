package dev.deepu.fast.app.actions

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThreadActionsUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @get:Rule val app = AppRig(compose)

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun archiveUndoRestoreAndRenameFromTheList() {
    app.pair(TITLE)
    app.show()
    app.waitFor { app.shows(TITLE) }

    menuOn(TITLE)
    compose.onNode(hasText("Archive")).performClick()
    app.waitFor { app.shows("Archived “$TITLE”") && !app.shows(TITLE) }
    app.waitFor { app.committed() == listOf("thread.archive") }

    compose.onNode(hasText("Undo")).performClick()
    app.waitFor { app.shows(TITLE) && !app.core.actions.value.actions.any() }

    menuOn(TITLE)
    compose.onNode(hasText("Archive")).performClick()
    app.waitFor { !app.shows(TITLE) && app.committed().count { it == "thread.archive" } == 2 }
    compose.onNode(hasContentDescription("Archived threads")).performClick()
    app.waitFor { app.shows(TITLE) }
    compose.onNode(hasText(TITLE)).performClick()
    compose.onNode(hasText("Restore to the list")).performClick()
    app.waitFor { !app.shows(TITLE) && app.shows("Restored “$TITLE”") }
    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    app.waitFor { app.shows(TITLE) }

    menuOn(TITLE)
    compose.onNode(hasText("Rename")).performClick()
    compose.onNode(hasSetTextAction()).performTextReplacement(RENAMED)
    compose.onNode(hasText("Save")).performClick()
    app.waitFor { app.shows(RENAMED) && !app.shows(TITLE) }
    app.waitFor { app.committed().lastOrNull() == "thread.metadata.update" }
    assertEquals(listOf("thread.archive", "thread.unarchive", "thread.archive", "thread.unarchive", "thread.metadata.update"), app.committed())
  }

  @Test
  fun aFailedSetupSaysWhichStepFailedAndRetryRunsTheSameMessageAgain() {
    val thread = app.pair(TITLE).threadId.value
    app.host.onStream("subscribeWorktreeSetup") { it.emit(Json.parseToJsonElement(FAILED_SETUP)) }
    app.world.failSetup(thread, "Couldn't fetch main")
    app.show()
    app.waitFor { app.shows(TITLE) }
    compose.onNode(hasText(TITLE)).performClick()
    app.waitFor { app.shows("Worktree setup failed") && app.shows("Fetch base branch") && app.shows("network unreachable") }
    compose.onNode(hasText("Worktree not made", substring = true)).performClick()
    app.waitFor { compose.onAllNodes(hasText("Project: work/project-site")).fetchSemanticsNodes().isNotEmpty() }

    compose.onNode(hasContentDescription("Close details")).performClick()
    compose.onNode(hasText("Retry")).performClick()
    app.waitFor { app.shows("Setting up worktree…") }
    assertEquals(false, app.shows("Retry") || app.shows("network unreachable"))
    val sent = synchronized(app.world) { app.world.ledger.committed.values.single { it.string("type") == "prepared-run.retry" } }
    assertEquals(thread, sent.string("threadId"))
  }

  private fun menuOn(title: String) {
    compose.onNode(hasText(title)).performTouchInput { longClick() }
    app.waitFor { app.shows("Delete…") }
  }

  private companion object {
    const val TITLE = "Fix scroll jump"
    const val RENAMED = "Scroll fix, take two"
    const val FAILED_SETUP =
      """{"threadId":"t","phase":"failed","startedAt":"2026-12-15T08:00:00.000Z","endedAt":"2026-12-15T08:00:02.000Z","branch":null,"baseRef":"main",
      "worktreePath":null,"setupScript":null,"stages":[{"id":"fetch","status":"failed","startedAt":null,"endedAt":null,"percent":null,
      "detail":"network unreachable","tail":[]}],"error":null,"sequence":3}"""
  }
}
