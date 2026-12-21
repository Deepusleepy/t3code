package dev.deepu.fast.app.thread

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.evidence.BodySection
import dev.deepu.fast.core.evidence.Cut
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.EvidenceModel
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.evidence.ItemBody
import dev.deepu.fast.core.evidence.SectionKind
import dev.deepu.fast.core.evidence.TextLines
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.present.WorkKind
import dev.deepu.fast.core.runtime.FileSave
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvidenceUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private class Handle : EvidenceHandle {
    override val model = MutableStateFlow(EvidenceModel(null, EvidenceState.Loading))
    var retries = 0
    var closed = 0

    override fun follow(ref: EvidenceRef) = Unit

    override fun retry() {
      retries++
    }

    override fun close() {
      closed++
    }
  }

  private val entry = WorkEntry(ItemId("c1"), WorkKind.Command, FeedLabel.Said("make"), null, live = false, failed = true, exitCode = 2, evidence = EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = false))
  private val command = WorkGroupRow("work:c1", null, FeedLabel.Said("make"), live = false, failed = true, entries = listOf(entry))

  private fun shows(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

  @Test
  fun anOpenedCommandShowsTheEndOfItsOutputSaysWhatIsMissingAndRetries() {
    val handle = Handle()
    var expanded by mutableStateOf(setOf("entry:c1"))
    var opened: Reading? = null
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, evidence = { handle }, onRead = { opened = it })
    compose.setContent { FastThemeProvider { Transcript(listOf<FeedRow>(command), OlderHistory.None, expanded, actions, rememberTranscriptHandle(), Modifier) } }
    compose.waitForIdle()
    assertTrue(shows("Loading output"))

    handle.model.value = EvidenceModel(null, EvidenceState.Failed, "Disk is busy")
    compose.waitForIdle()
    assertTrue(shows("Disk is busy"))
    compose.onNode(hasText("Retry")).performClick()
    assertEquals(1, handle.retries)

    val output = List(500) { "line $it" }.joinToString("\n")
    handle.model.value = EvidenceModel(ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(output), Cut.Host))), EvidenceState.Ready)
    compose.waitForIdle()
    assertTrue(shows("line 499") && !shows("line 100") && shows("Cut short by the host"))
    compose.onNode(hasText("Show all 500 lines")).performClick()
    assertEquals(output, opened!!.lines.text)

    expanded = emptySet()
    compose.waitForIdle()
    assertEquals(1, handle.closed)
  }

  @Test
  fun sentMessagesAndRepliesCopyWhole() {
    val sent = UserMessageRow("u", null, MessageId("u"), "Run the checks", emptyList(), 0, Delivery.Sent)
    val reply = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of("All **green**."), MarkdownParser.parse("All **green**."), false)
    compose.setContent { FastThemeProvider { Transcript(listOf(sent, reply), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }), rememberTranscriptHandle(), Modifier) } }
    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
    val copied = (0..1).map {
      compose.onAllNodes(hasContentDescription("Copy message"))[it].performClick()
      compose.waitForIdle()
      clipboard.primaryClip!!.getItemAt(0).text.toString()
    }
    assertEquals(listOf("Run the checks", "All **green**."), copied)
  }

  @Test
  fun aPlanIsSavedWhereTheUserSaysAndAFailedSaveCanBeTriedAgain() {
    val asked = ArrayList<Pair<String, String>>()
    var outcome: FileSave = FileSave.Refused("Path leaves the workspace")
    val plan = PlanRow("plan:p1", null, ItemId("p1"), TextChunks.of("# Plan\n\nShip it\n\n"), null, streaming = false)
    compose.setContent {
      FastThemeProvider {
        SavePlan(plan, { path, contents ->
          asked += path to contents
          CompletableDeferred(outcome)
        }, {})
      }
    }
    assertTrue(shows("is replaced"))
    compose.onNode(hasText("Save")).performClick()
    compose.waitForIdle()
    assertTrue(shows("Path leaves the workspace"))
    outcome = FileSave.Saved("docs/plan.md")
    compose.onNode(hasSetTextAction()).performTextReplacement("docs/plan.md")
    compose.onNode(hasText("Save")).performClick()
    compose.waitForIdle()
    assertTrue(shows("Plan saved to workspace") && shows("docs/plan.md"))
    assertEquals(listOf("plan.md", "docs/plan.md").map { it to "# Plan\n\nShip it\n" }, asked)
  }

  @Test
  fun aReaderKeepsTheirPlaceWhenLongRepliesAreParsedAroundThem() {
    val text = List(120) { "Paragraph $it " + "word ".repeat(60).trim() }.joinToString("\n\n")
    fun reply(id: String, parsed: Boolean) = AssistantMessageRow(id, null, MessageId(id), TextChunks.of(text), if (parsed) MarkdownParser.parse(text) else null, false)
    var rows by mutableStateOf<List<FeedRow>>(listOf(reply("a", false), reply("b", false)))
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> })
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.height(600.dp))
      }
    }
    compose.waitForIdle()
    val middleOfB = TranscriptItems(rows, null).let { items -> items.indexOfKey("b") + (items.count - items.indexOfKey("b")) / 2 }
    compose.runOnIdle { runBlocking { handle.list.scrollToItem(middleOfB, 30) } }
    compose.waitForIdle()
    val before = handle.list.layoutInfo.visibleItemsInfo.first().let { it.key to it.offset }

    rows = listOf(reply("a", true), rows[1])
    compose.waitForIdle()
    assertEquals(before, handle.list.layoutInfo.visibleItemsInfo.first().let { it.key to it.offset })

    rows = listOf(rows[0], reply("b", true))
    compose.waitForIdle()
    val shown = TranscriptItems(rows, null)
    val first = handle.list.layoutInfo.visibleItemsInfo.first().index - shown.indexOfKey("b")
    assertEquals(0.5, first / (shown.count - shown.indexOfKey("b")).toDouble(), 0.08)
  }
}
