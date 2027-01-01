package dev.deepu.fast.app.git

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.core.git.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-320dpi")
class GitSheetTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val announces = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
  private val status = GitStatus(true, "main", true, true, 3, 1, true, 1, null, "/repo", files = listOf("change"))
  private var draft by mutableStateOf(GitDraft())
  private val ready = GitState(
    status = status, canWrite = true, canSwitch = true,
    branches = listOf(GitBranch("main", false, true, "/repo"), GitBranch("origin/feature", true, false, null)),
  )

  @Composable
  private fun Content(state: GitState, search: (String) -> Unit = {}, submit: (GitAction, String?) -> Unit) {
    GitContent(state.copy(draft = draft), {}, search, {}, submit, {}) { _, change -> draft = change(draft) }
  }

  @Test fun worktreeUsesValidatedBranchAndPartialSuccessOffersOnlyLinkRetry() {
    var state by mutableStateOf(ready.copy(status = status.copy(dirty = false)))
    val actions = mutableListOf<GitAction>()
    compose.setContent {
      FastThemeProvider(dark = true) {
        Content(state) { action, _ -> actions.add(action) }
      }
    }
    compose.onNodeWithText("Create branch").performClick()
    val field = compose.onNodeWithContentDescription("New branch name")
    val create = compose.onNodeWithText("Create worktree and link thread")
    field.performTextReplacement("../bad")
    create.assertIsNotEnabled()
    field.performTextReplacement("feature/test")
    val wait = "Wait for the active run to finish before switching worktrees."
    compose.runOnIdle { state = state.copy(worktreeBlocker = wait) }
    create.performScrollTo().assertIsNotEnabled()
    compose.onNodeWithText(wait).assertIsDisplayed()
    compose.runOnIdle { state = state.copy(worktreeBlocker = null) }
    create.performScrollTo().performClick()
    compose.runOnIdle { state = state.copy(unlinked = CreatedWorktree("/repo/test", "feature/test")) }
    compose.onNodeWithText("/repo/test").assertIsDisplayed()
    create.assertDoesNotExist()
    compose.runOnIdle { state = state.copy(worktreeBlocker = wait) }
    compose.onNodeWithText("Retry link").assertIsNotEnabled()
    compose.onNodeWithText(wait).assertIsDisplayed()
    compose.runOnIdle { state = state.copy(worktreeBlocker = null) }
    compose.onNodeWithText("Retry link").performClick()
    assertEquals(listOf<GitAction>(GitAction.CreateWorktree("feature/test"), GitAction.RetryLink), actions)
    compose.runOnIdle { state = state.copy(canSwitch = false) }
    compose.onNodeWithText("Retry link").assertIsNotEnabled()
  }

  @Test
  fun defaultBranchConfirmationKeepsTheMessageAndCannotCarryAcrossCheckouts() {
    var state by mutableStateOf(ready)
    val actions = mutableListOf<Pair<GitAction, String?>>()
    compose.setContent {
      FastThemeProvider(dark = false) {
        FastSheet(true, {}) {
          Content(state) { action, branch -> actions.add(action to branch) }
        }
      }
    }
    val commit = compose.onNodeWithText("Commit & Push")
    commit.assertIsNotEnabled()
    compose.onNodeWithContentDescription("Commit message").performTextInput("Fix branch picker")
    commit.assertIsEnabled().assertHeightIsAtLeast(48.dp).performScrollTo().assertIsDisplayed().performClick()
    assertTrue(actions.isEmpty())
    compose.onNodeWithText("Confirm push").performClick()
    assertEquals(GitAction.Commit("Fix branch picker", true, setOf("change")), actions.single().first)
    assertEquals("main", actions.single().second)
    compose.onNodeWithText("Push").performClick()
    compose.runOnIdle { state = ready.copy(status = status.copy(branch = "topic", isDefault = false)) }
    compose.onNodeWithText("Confirm push").assertDoesNotExist()
    compose.runOnIdle { state = state.copy(busy = GitOperation.Push) }
    compose.onNodeWithText(GitWords.progress(GitOperation.Push), useUnmergedTree = true).assert(announces)
    commit.assertIsNotEnabled()
    compose.onNodeWithText("Pull").assertIsNotEnabled()
  }

  @Test
  fun branchCreationValidatesAndReadOnlyAccessRemovesWrites() {
    var state by mutableStateOf(ready)
    var sent: GitAction? = null
    compose.setContent {
      FastThemeProvider(dark = true) {
        FastSheet(true, {}) {
          Content(state, { state = state.copy(query = it) }) { action, _ -> sent = action }
        }
      }
    }
    compose.onNodeWithContentDescription("Search branches").performTextInput("topic")
    compose.onNodeWithText("Create branch").assertIsEnabled().performScrollTo().assertIsDisplayed().performClick()
    val field = compose.onNodeWithContentDescription("New branch name")
    field.assertTextContains("topic").performTextReplacement("-bad")
    val create = compose.onNodeWithText("Create and switch")
    create.assertIsNotEnabled()
    compose.onNodeWithText(GitWords.invalidName, useUnmergedTree = true).assert(announces)
    field.performTextReplacement("feature/mobile")
    create.assertIsEnabled().performScrollTo().assertIsDisplayed().performClick()
    assertEquals(GitAction.Create("feature/mobile"), sent)
    compose.runOnIdle { state = ready.copy(canSwitch = false, canWrite = false) }
    compose.onNodeWithText("Push").assertDoesNotExist()
    compose.onNodeWithText("Commit").assertDoesNotExist()
    compose.onNodeWithText("Create and switch").assertDoesNotExist()
    compose.onNodeWithText("origin/feature").assertIsNotEnabled()
  }

  @Test
  fun sheetTextMeetsContrastInBothThemes() {
    for (colors in listOf(LightTheme.colors, DarkTheme.colors)) {
      for (background in listOf(colors.groupedCard, colors.sheet)) {
        for (text in listOf(colors.foreground, colors.foregroundMuted, colors.primaryText, colors.dangerForeground)) {
          val a = text.luminance()
          val b = background.luminance()
          assertTrue((maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f) >= 4.5f)
        }
      }
    }
  }

  @Test fun generatedAndManualCommitsOnlyStageTheReviewedPathsEvenAfterSelectAll() {
    val tree = status.copy(files = listOf("a", "b"), changedFiles = 2)
    val actions = mutableListOf<GitAction>()
    compose.setContent {
      FastThemeProvider { Content(ready.copy(status = tree)) { action, _ -> actions.add(action) } }
    }
    compose.onNodeWithText("Generate message & commit…").performClick()
    compose.onNodeWithText("Generate a message and commit 2 files to the default branch main?").assertIsDisplayed()
    compose.onNodeWithText("Confirm commit").performClick()
    compose.onNodeWithText("a").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
      .performClick().assertIsOff()
    compose.onNodeWithText("Clear all").assertIsDisplayed()
    compose.onNodeWithText("Select all").performClick()
    compose.onNodeWithText("a").assertIsOn()
    compose.onNodeWithContentDescription("Commit message").performTextInput("Resolve merge")
    compose.onNodeWithText("Commit & Push").performScrollTo().performClick()
    compose.onNodeWithText("Confirm push").performClick()
    assertEquals(listOf<GitAction>(GitAction.Commit(null, paths = setOf("a", "b")),
      GitAction.Commit("Resolve merge", push = true, paths = setOf("a", "b"))), actions)
  }

  @Test fun reconnectPreservesExclusionsWithTheDraftAndBlocksAnIncompleteFileList() {
    val tree = status.copy(files = listOf("a", "b"), changedFiles = 2, isDefault = false)
    var state by mutableStateOf(ready.copy(status = tree))
    var sent: GitAction? = null
    compose.setContent {
      FastThemeProvider { Content(state) { action, _ -> sent = action } }
    }
    compose.onNodeWithText("a").performClick()
    compose.onNodeWithContentDescription("Commit message").performTextInput("Only b")
    compose.runOnIdle { state = GitState(statusError = "Host offline") }
    compose.onNodeWithText("Commit").assertDoesNotExist()
    compose.runOnIdle { state = ready.copy(status = tree.copy(files = emptyList())) }
    compose.onNodeWithText("Commit").assertIsNotEnabled()
    compose.runOnIdle { state = ready.copy(status = tree) }
    compose.onNodeWithText("a").assertIsOff()
    compose.onNodeWithText("Commit").performScrollTo().performClick()
    assertEquals(GitAction.Commit("Only b", paths = setOf("b")), sent)
  }

  @Test fun dirtyStatusWithoutFilesRequiresReviewEvenWithNoPriorExclusions() {
    val state = ready.copy(status = status.copy(files = emptyList()))
    compose.setContent {
      FastThemeProvider {
        Content(state) { _, _ -> error("Unreviewed commit") }
      }
    }
    compose.onNodeWithText("Refresh to review your file selection before committing.").assertIsDisplayed()
    compose.onNodeWithText("Generate message & commit…").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Commit message").performTextInput("Fix")
    compose.onNodeWithText("Commit").assertIsNotEnabled()
    compose.onNodeWithText("Commit & Push").assertIsNotEnabled()
  }

  @Test fun protectedBranchRequiresConfirmationForManualAndGeneratedSelections() {
    val protected = status.copy(branch = "stable", isDefault = false, isProtected = true, changedFiles = 2, files = listOf("a", "b"))
    val actions = mutableListOf<GitAction>()
    compose.setContent {
      FastThemeProvider { Content(ready.copy(status = protected)) { action, _ -> actions.add(action) } }
    }
    compose.onNodeWithText("Clear all").performClick()
    compose.onNodeWithText("Generate message & commit…").assertIsNotEnabled()
    compose.onNodeWithText("b").performClick().assertIsOn()
    compose.onNodeWithText("Generate message & commit…").performClick()
    compose.onNodeWithText("Generate a message and commit 1 file to the protected branch stable?").assertIsDisplayed()
    assertTrue(actions.isEmpty())
    compose.onNodeWithText("Confirm commit").performClick()
    assertEquals(GitAction.Commit(null, paths = setOf("b")), actions.single())
    compose.onNodeWithContentDescription("Commit message").performTextInput("fix")
    compose.onNodeWithText("Commit").performScrollTo().performClick()
    compose.onNodeWithText("Commit 1 file to the protected branch stable?").assertIsDisplayed()
    compose.onNodeWithText("Cancel").performClick()
    compose.onNodeWithText("Push").performScrollTo().performClick()
    compose.onNodeWithText("Confirm push").performClick()
    assertEquals(listOf(GitAction.Commit(null, paths = setOf("b")), GitAction.Push), actions)
  }
}
