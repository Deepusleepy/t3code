package dev.deepu.fast.app.files

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.ui.MarkdownBlocks
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.fakehost.writeDemo
import dev.deepu.fast.core.files.FileLink
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class FilesFlowTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread).apply { files.writeDemo() }

  private lateinit var core: T3Core

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun linesFoundInTheTreeAreQuotedIntoTheThreadsMessage() {
    openFiles()
    if (!shows("feed")) tap("src")
    waitFor("feed")
    if (!shows("FeedList.tsx")) tap("feed")
    waitFor("FeedList.tsx")
    tap("FeedList.tsx")
    val code = page("import { memo }")
    code.performTouchInput { tapRow(4) }
    waitFor("Line 5")
    code.performTouchInput { tapRow(6) }
    waitFor("Lines 5–7")
    compose.onNode(hasText("Quote")).performClick()
    compose.waitUntil(WAIT_MS) { !shows("Lines 5–7") }
    back()
    waitFor("FeedList.tsx")
    back()
    waitFor("`src/feed/FeedList.tsx:5-7`\n```tsx\nexport interface FeedListProps {\n  readonly rows: ReadonlyArray<string>;\n}\n```")
  }

  @Test
  fun aSearchedFileCanBeSearchedInsideCopiedByWordAndLeftOneStepAtATime() {
    openFiles()
    compose.onNode(hasSetTextAction()).performTextInput("schema")
    waitFor("schema.ts")
    tap("schema.ts")
    page("Field 1 of")
    compose.onNode(hasContentDescription("Find")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("defineField(\"field-19998\"")
    waitFor("1/1")
    page("field-19998")
    back()
    page("field-19998")

    compose.onNode(hasContentDescription("More")).performClick()
    compose.onNode(hasText("Go to line")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("1")
    compose.onNode(hasText("Go")).performClick()
    page("Field 1 of").performTouchInput {
      val afterNumbers = 26 * density + 5 * painter().cell
      down(Offset(afterNumbers + "export int".length * painter().cell, rowHeight() * 1.5f))
      advanceEventTime(1_000)
      up()
    }
    waitFor("Line 2")
    compose.onNode(hasText("Copy")).performClick()
    assertEquals("interface", compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString())
  }

  @Test
  fun aDragOverTheLineNumbersChoosesEveryLineItPasses() {
    openFiles()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("package.json"))
    tap("package.json")
    page("\"demo\"").performTouchInput {
      down(Offset(4f, rowHeight() * 1.5f))
      moveTo(Offset(4f, rowHeight() * 2.5f))
      moveTo(Offset(4f, rowHeight() * 5.5f))
      up()
    }
    waitFor("Lines 2–6")
  }

  @Test
  fun aSubagentsApprovalIsOneTapAwayWhileAFileIsOpen() {
    openFiles()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("package.json"))
    tap("package.json")
    page("\"demo\"")
    val (parent, child) = core.threads.value.rows.map { it.ref.threadId.value }
    world.nest(child, parent)
    world.ask(child, listOf("r1" to "rm -rf build"))
    waitFor("This thread needs your approval")
    tap("This thread needs your approval")
    waitFor("rm -rf build", substring = true)
    world.resolve(child, "r1")
    compose.waitUntil(WAIT_MS) { !shows("rm -rf build", substring = true) }
  }

  @Test
  fun filesNamedInAReplyOpenAndEverythingElseStaysAsItWas() {
    val opened = ArrayList<FileLink>()
    val blocks = MarkdownParser.parse("[feed](src/feed/FeedList.tsx#L10-L12)\n\n`src/a.ts:7`\n\n`/compact`\n\n[site](https://example.com/a.ts)")
    compose.setContent {
      FastThemeProvider(dark = false) {
        CompositionLocalProvider(LocalFileLinks provides { opened += it }) { MarkdownBlocks(blocks, LightTheme.assistantMd) }
      }
    }
    for (text in listOf("feed", "src/a.ts:7", "/compact")) compose.onNode(hasText(text)).performTouchInput { down(Offset(8f, height / 2f)); up() }
    compose.waitForIdle()
    assertEquals(listOf(FileLink("src/feed/FeedList.tsx", 10, 12), FileLink("src/a.ts", 7)), opened)
  }

  private fun openFiles() {
    core = pairedCore()
    val request = LaunchRequest(1, thread = core.threads.value.rows.first().ref)
    val pairings = Pairings(core, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(core, pairings, mutableIntStateOf(0), MutableStateFlow(request)) } }
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasContentDescription("Files")).fetchSemanticsNodes().isNotEmpty() }
    compose.waitUntil(WAIT_MS) {
      compose.onAllNodes(hasContentDescription("Files"))[0].performClick()
      shows("Files")
    }
    waitFor("src")
  }

  private fun pairedCore(): T3Core {
    val dir = File(compose.activity.filesDir, "files").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking {
      withTimeout(WAIT_MS) {
        core.startup.first { it is Startup.Ready }
        check(core.pair(world.pairingLink) is PairResult.Paired)
        core.threads.first { it.rows.isNotEmpty() }
      }
    }
    return core
  }

  private fun page(text: String): SemanticsNodeInteraction {
    waitFor(text, substring = true)
    return compose.onAllNodes(hasText(text, substring = true))[0]
  }

  private fun painter() = SourcePainter(LightTheme, compose.density)

  private fun rowHeight() = painter().rowHeight.toFloat()

  private fun TouchInjectionScope.tapRow(row: Int) {
    down(Offset(width / 2f, rowHeight() * (row + 0.5f)))
    up()
  }

  private fun tap(text: String) = compose.onAllNodes(hasText(text))[0].performClick()

  private fun back() = compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

  private fun waitFor(text: String, substring: Boolean = false) = compose.waitUntil(WAIT_MS) { shows(text, substring) }

  private fun shows(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

  private companion object {
    const val WAIT_MS = 15_000L
  }
}
