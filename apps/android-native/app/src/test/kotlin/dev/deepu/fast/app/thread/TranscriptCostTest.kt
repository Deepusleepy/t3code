package dev.deepu.fast.app.thread

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import android.view.View
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.UserMessageRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptCostTest {
  @get:Rule val compose = createComposeRule()

  private val words = "the agent read the file and changed how the parser keeps its place while text arrives ".repeat(4)
  private fun paragraph(n: Int) = "Paragraph **$n** " + words.take(220) + "`code$n`."
  private fun list(n: Int, size: Int) = List(size) { "- item $n.$it " + words.take(110) }.joinToString("\n")
  private fun code(n: Int, lines: Int) = "```kotlin\n" + List(lines) { "val value${n}_$it = compute(\"$it\", $n)" }.joinToString("\n") + "\n```"
  private fun table(n: Int, rows: Int) = "| Name | What | Before | After | Note |\n| --- | --- | --- | --- | --- |\n" + List(rows) { "| cell $n.$it | reads the file | $it ms | ${it / 2} ms | fine |" }.joinToString("\n")

  private val shapes =
    mapOf(
      "3.9 KB reply" to listOf("## Done", paragraph(1), list(1, 6), paragraph(2), code(1, 15), "## Next", paragraph(3), paragraph(4), list(2, 5), paragraph(5), paragraph(6)),
      "code 60" to listOf(paragraph(1), code(1, 60), paragraph(2)),
      "table 28" to listOf(paragraph(1), table(1, 28), paragraph(2)),
      "list 28" to listOf(paragraph(1), list(1, 28), paragraph(2)),
    )

  private fun replies(blocks: List<String>, times: Int): List<FeedRow> =
    List(times) { n ->
      val text = blocks.joinToString("\n\n")
      listOf(UserMessageRow("u$n", null, MessageId("u$n"), "Go on", emptyList(), 0, Delivery.Sent), AssistantMessageRow("a$n", null, MessageId("a$n"), TextChunks.of(text), MarkdownParser.parse(text), false))
    }.flatten()

  @Test
  fun disabledGlassAllocatesNoSampleLayers() {
    val layers = mutableSetOf<GraphicsLayer>()
    compose.setContent {
      FastThemeProvider {
        val context = LocalView.current.context
        val hardware = remember { object : View(context) { override fun isHardwareAccelerated() = true } }
        val graphics = LocalGraphicsContext.current
        val counted = remember(graphics) {
          object : GraphicsContext by graphics {
            override fun createGraphicsLayer() = graphics.createGraphicsLayer().also { layers.add(it) }
          }
        }
        CompositionLocalProvider(LocalView provides hardware) {
          ThreadChrome(top = {
            CompositionLocalProvider(LocalGraphicsContext provides counted) {
              Row {
                val shared = Modifier.size(48.dp).glassSurface(GlassStyle.Control, 50.dp)
                Spacer(shared)
                Spacer(shared)
              }
            }
          }, bottom = {}, content = { _, _ -> }) {}
        }
      }
    }
    compose.runOnIdle { assertEquals(0, layers.size) }
  }

  @Test
  fun fullBleedTranscriptKeepsTheReadingAnchorAndFollowsTheEndWhenTheDockResizes() {
    val rows = replies(listOf("A short reply"), 40)
    var dock by mutableStateOf(52.dp)
    var feedCompositions = 0
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        ThreadChrome({ Spacer(Modifier.height(56.dp)) }, { Spacer(Modifier.height(dock)) }, { top, bottom ->
          androidx.compose.runtime.SideEffect { feedCompositions++ }
          Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.fillMaxSize(), topInset = top, bottomInset = bottom)
        }, overlays = {})
      }
    }
    val before = compose.runOnIdle { handle.list.layoutInfo }
    val initialCompositions = feedCompositions
    dock = 360.dp
    compose.runOnIdle {
      val after = handle.list.layoutInfo
      assertEquals(initialCompositions, feedCompositions)
      assertEquals(before.viewportSize.height, after.viewportSize.height)
      assertEquals(with(compose.density) { 308.dp.toPx() }, (after.afterContentPadding - before.afterContentPadding).toFloat(), 1f)
      assertEquals(true, handle.atEnd)
      runBlocking { handle.list.scrollToItem(18, 19) }
    }
    fun anchor() = compose.runOnIdle { handle.list.firstVisibleItemIndex to handle.list.firstVisibleItemScrollOffset }
    val reading = anchor()
    dock = 52.dp
    assertEquals(18 to 19, reading)
    assertEquals(reading, anchor())
    dock = 280.dp
    assertEquals(reading, anchor())
  }

  @Test
  fun noStepOfAScrollBringsInMoreNewTextThanAPartOfAReply() {
    var rows by mutableStateOf(emptyList<FeedRow>())
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.size(412.dp, 700.dp))
      }
    }
    fun charactersByTextNode() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes().associate { node -> node.id to node.config[SemanticsProperties.Text].sumOf { it.length } }
    val mostNewTextNodesAndCharacters =
      shapes.mapValues { (_, blocks) ->
        rows = replies(blocks, 3)
        compose.waitForIdle()
        compose.runOnIdle { runBlocking { handle.list.scrollToItem(0) } }
        compose.waitForIdle()
        var seen = charactersByTextNode()
        List(60) {
          compose.runOnIdle { handle.list.dispatchRawDelta(180f) }
          val shown = charactersByTextNode()
          val newNodes = shown - seen.keys
          seen = shown
          newNodes.size to newNodes.values.sum()
        }.let { steps -> steps.maxOf { it.first } to steps.maxOf { it.second } }
      }
    assertEquals(emptyMap<String, Pair<Int, Int>>(), mostNewTextNodesAndCharacters.filterValues { (nodes, characters) -> nodes > 50 || characters > 1_200 })
  }
}
