package dev.deepu.fast.app.changes

import android.content.ComponentCallbacks2
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.details.DetailsWords
import dev.deepu.fast.app.details.ThreadDetailsPanel
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.changes.ChangeScope
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.Reply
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
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
class ThreadToolsTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  @Test
  fun aChangedPatchKeepsTheSelectionAndAValidatedCommentAppendsOnce() {
    val ref = rig.pair()
    val tools = rig.core.tools(ref.environmentId)
    val workspace = checkNotNull(tools.workspace(ref.threadId))
    tools.close()
    val draft = rig.core.thread(ref)
    draft.edit("Keep this")
    draft.close()
    var quotes = 0
    var callbacks = 0
    val core = object : T3Core by rig.core {
      override fun addToDraft(ref: ThreadRef, text: String): Boolean {
        assertEquals(workspace.thread, ref.threadId)
        quotes++
        return rig.core.addToDraft(ref, text)
      }
    }
    compose.setContent { FastThemeProvider(true) { ChangesScreen(core, workspace, ChangeScope.Uncommitted, {}, { callbacks++ }) } }
    val line = hasContentDescription("New line 1")
    rig.waitFor { compose.onAllNodes(line).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasContentDescription("Viewed")).performClick()
    compose.onNode(hasContentDescription("Fold file")).performClick()
    compose.onNode(line).assertDoesNotExist()
    compose.onNode(hasContentDescription("Expand file")).performClick()
    compose.onNode(line).performClick()
    compose.onNode(hasText("Comment")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Explain this")
    val before = rig.world.diffText
    rig.world.diffText = before.replace("+new", "+now")
    compose.onNode(hasText("Quote")).performClick()
    rig.waitFor { rig.shows("Refresh to see", true) }
    assertEquals(0, quotes)
    compose.onNode(hasText("New 1")).assertExists()
    rig.world.diffText = before
    compose.onNode(hasText("Quote")).performClick()
    rig.waitFor { callbacks == 1 }
    assertEquals(1, quotes)
    val resumed = rig.core.thread(ref)
    var text = ""
    rig.waitForCore { resumed.claim(text)?.let { text = it }; text.contains("Explain this") }
    assertTrue(text, text.startsWith("Keep this\n\nUncommitted"))
    assertTrue(text, text.endsWith("new\n```\n\nExplain this"))
    resumed.close()
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun aPanelReadsOnlyWhileVisibleAndBackLeavesTheThreadOpen() {
    rig.world.providerThreadId = "active"
    val ref = rig.pair()
    rig.world.projectionFields = mapOf("providerThreads" to Json.parseToJsonElement(
      """[{"id":"active","appThreadId":"${ref.threadId.value}","contextUsage":{"usedTokens":42}}]""",
    ))
    val handle = rig.core.thread(ref)
    rig.waitForCore { handle.model.value.confirmedSession != null }
    val load = "server.getHostResources"
    val projection = "orchestration.getThreadProjection"
    val owner = object : LifecycleOwner {
      override val lifecycle = LifecycleRegistry(this)
    }
    fun moveTo(state: Lifecycle.State) = compose.runOnIdle { owner.lifecycle.currentState = state }
    moveTo(Lifecycle.State.RESUMED)
    var open by mutableStateOf(false)
    compose.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides owner) {
        FastThemeProvider {
          val model by handle.model.collectAsState()
          if (open) ThreadDetailsPanel(rig.core, ref, model, {}, {}, { open = false })
        }
      }
    }
    compose.runOnIdle { assertTrue(rig.host.requestsFor(load).isEmpty()); open = true }
    rig.waitFor { rig.shows("37.5% CPU") && rig.host.requestsFor(projection).size == 1 }
    moveTo(Lifecycle.State.STARTED)
    rig.waitFor { !rig.shows("37.5% CPU") }
    moveTo(Lifecycle.State.RESUMED)
    rig.waitFor { rig.shows("37.5% CPU") && rig.host.requestsFor(projection).size == 2 }
    compose.onNode(hasText("RAM", substring = true)).assertDoesNotExist()
    rig.waitFor("Context · 42 tokens")
    rig.host.onCall(projection) { Reply.Silent }
    compose.onNode(hasContentDescription("Refresh details")).performClick()
    rig.waitFor { rig.shows("37.5% CPU") && rig.host.requestsFor(projection).size == 3 }
    compose.onNode(hasText("Context · 42 tokens")).assertExists()
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    rig.waitFor { !open && !rig.shows("37.5% CPU") }
    val requests = rig.host.requestsFor(projection).size
    moveTo(Lifecycle.State.STARTED)
    moveTo(Lifecycle.State.RESUMED)
    compose.waitForIdle()
    assertEquals(3, rig.host.requestsFor(load).size)
    assertEquals(requests, rig.host.requestsFor(projection).size)
    assertNotNull(handle.model.value.confirmedSession)
    moveTo(Lifecycle.State.DESTROYED)
    handle.close()
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun jumpingToAnOffscreenFileLoadsOnlyVisiblePatchesAndRefreshDropsSelection() {
    val ref = rig.pair()
    val tools = rig.core.tools(ref.environmentId)
    val workspace = checkNotNull(tools.workspace(ref.threadId))
    tools.close()
    val tag = "review.getDiffPreview"
    val files = (1..60).joinToString { """{"path":"file$it","previousPath":null,"additions":1,"deletions":1}""" }
    rig.host.onCall(tag) { request ->
      val file = (request.payload["file"] as? JsonObject)?.get("path")?.jsonPrimitive?.content
      val patch = if (file == null) "" else rig.world.diffText.replace("demo.txt", file)
      val listing = if (file == null) files else ""
      Reply.Success(Json.parseToJsonElement("""{"cwd":"${workspace.root}","generatedAt":"2026-12-15T08:00:00.000Z","sources":[
        {"id":"w","kind":"working-tree","title":"Changes","baseRef":null,"headRef":null,"diff":${JsonPrimitive(patch)},
        "files":[$listing],"patchesDeferred":${file == null},"diffHash":"revision","truncated":false}]}"""))
    }
    compose.setContent { FastThemeProvider { ChangesScreen(rig.core, workspace, ChangeScope.Uncommitted, {}, {}) } }
    rig.waitFor { compose.onAllNodes(hasContentDescription("Old line 1")).fetchSemanticsNodes().isNotEmpty() }
    fun asked() = rig.host.requestsFor(tag).mapNotNull { (it.payload["file"] as? JsonObject)?.get("path")?.jsonPrimitive?.content }
    assertFalse("file60" in asked())
    compose.onNode(hasText("Jump to file")).performClick()
    val target = hasText("Changes · file60")
    compose.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(target)
    compose.onNode(target).performClick()
    rig.waitFor { "file60" in asked() }
    assertFalse("file30" in asked())
    compose.onAllNodes(hasContentDescription("Old line 1")).onLast().performClick()
    rig.waitFor("Old 1")
    compose.runOnUiThread { compose.activity.application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) }
    compose.onNode(hasText("Old 1")).assertExists()
    compose.onNode(hasContentDescription("Refresh changes")).performClick()
    rig.waitFor { !rig.shows("Old 1") }
  }

  @Test
  fun noInventedCapacitySampleOrReset() {
    val lines = DetailsWords.load(HostResources(1, null, 20, 50, emptyList(), null, null))
    assertEquals("RAM · 30 bytes / 50 bytes", lines.last())
    assertEquals(2, lines.size)
    assertEquals("RAM · 0 bytes / 50 bytes", DetailsWords.load(HostResources(1, null, 51, 50, emptyList(), null, null)).last())
    assertEquals("Context · 78 tokens", DetailsWords.context(ContextUsage(78, null)))
    val limits = UsageLimits("2026-01-01T00:00:00Z", false, null, null, listOf(UsageWindow("w", "session", "Daily", emptyList(), emptyList(), 10.0, null)))
    val words = DetailsWords.usage(limits, 1_900_000_000_000)
    assertTrue(words.first().startsWith("Out of date"))
    assertFalse(words.last().contains("Resets"))
    assertEquals(listOf("Usage unavailable"), DetailsWords.usage(limits.copy(unavailable = "offline"), 0))
  }
}
