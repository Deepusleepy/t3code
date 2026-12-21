package dev.deepu.fast.app.thread

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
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
import dev.deepu.fast.core.runtime.FileWrite
import dev.deepu.fast.core.runtime.FileWriteState
import dev.deepu.fast.core.runtime.SavePlace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvidenceUiTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private class Handle : EvidenceHandle {
    override val model = MutableStateFlow(EvidenceModel(null, EvidenceState.Loading))
    var retries = 0
    var closed = 0
    var watched = true
    var whole: ItemBody? = null

    override fun follow(ref: EvidenceRef) = Unit

    override fun watch(visible: Boolean) {
      watched = visible
    }

    override suspend fun whole(): ItemBody? = whole ?: model.value.body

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
    assertTrue(shows("line 499") && !shows("line 100") && shows("The end is missing"))
    compose.onNode(hasText("Show all 500 lines")).performClick()
    compose.waitForIdle()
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
  fun aRunningCommandDrawsItsLastLinesAndOpensOrCopiesAllOfThemKeepingTheCopyOutOfThePreview() {
    val handle = Handle()
    var opened: Reading? = null
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, evidence = { handle }, onRead = { opened = it })
    val all = List(900) { "line $it" }.joinToString("\n")
    handle.model.value = EvidenceModel(ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of("line 898\nline 899"), Cut.None, count = 900, partial = true))), EvidenceState.Live)
    handle.whole = ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(all))))
    compose.setContent { FastThemeProvider { Transcript(listOf<FeedRow>(command), OlderHistory.None, setOf("entry:c1"), actions, rememberTranscriptHandle(), Modifier) } }
    compose.waitForIdle()
    assertTrue(shows("line 899") && shows("Running"))
    compose.onNode(hasText("Show all 900 lines")).performClick()
    compose.waitForIdle()
    assertEquals(all, opened!!.lines.text)
    compose.onNode(hasText("Copy")).performClick()
    compose.waitForIdle()
    val clip = compose.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
    assertEquals(all, clip.getItemAt(0).text.toString())
    assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
  }

  @Test
  fun aCommandScrolledOutOfItsGroupOrCoveredByTheReaderIsNotWatched() {
    val handles = HashMap<ItemId, Handle>()
    val entries = List(6) { entry.copy(itemId = ItemId("c$it")) }
    var covered by mutableStateOf(false)
    val actions =
      TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, evidence = { opened ->
        Handle().also {
          it.model.value = EvidenceModel(ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of("line\n".repeat(16))))), EvidenceState.Live)
          handles[opened.itemId] = it
        }
      }, covered = { covered })
    val group = WorkGroupRow("work", null, FeedLabel.Said("Ran 6 commands"), live = true, failed = false, entries = entries)
    compose.setContent {
      FastThemeProvider { Transcript(listOf<FeedRow>(group), OlderHistory.None, entries.mapTo(HashSet()) { "entry:" + it.itemId.value } + "work", actions, rememberTranscriptHandle(), Modifier.height(700.dp)) }
    }
    compose.waitForIdle()
    fun watched() = entries.filter { handles.getValue(it.itemId).watched }.map { it.itemId.value }
    assertTrue(watched().toString(), "c0" in watched() && "c5" !in watched())
    compose.onNode(hasScrollAction() and hasAnyAncestor(hasScrollAction())).performTouchInput { repeat(20) { swipeUp() } }
    compose.waitForIdle()
    assertTrue(watched().toString(), "c0" !in watched() && "c5" in watched())
    covered = true
    compose.waitForIdle()
    assertEquals(emptyList<String>(), watched())
    covered = false
    compose.waitForIdle()
    assertTrue("c5" in watched())
  }

  private class Write(first: FileWriteState = FileWriteState.Waiting) : FileWrite {
    override val state = MutableStateFlow(first)

    override fun cancel() = state.compareAndSet(FileWriteState.Waiting, FileWriteState.Ended(FileSave.Cancelled))
  }

  private val plan = PlanRow("plan:p1", null, ItemId("p1"), TextChunks.of("# Plan\n\nShip it\n\n"), null, streaming = false)

  @Test
  fun aPlanIsSavedInTheFolderShownAndAThreadThatMovedAsksAgain() {
    val asked = ArrayList<Triple<String, String, String>>()
    val outcomes = ArrayDeque(listOf(FileSave.Refused("Path leaves the workspace"), FileSave.Moved(SavePlace.Folder("/work/b")), FileSave.Saved("docs/plan.md")))
    compose.setContent {
      FastThemeProvider {
        SavePlan(plan, { SavePlace.Folder("/work/a") }, { folder, path, contents ->
          asked += Triple(folder.path, path, contents)
          Write(FileWriteState.Ended(outcomes.removeFirst()))
        }, {})
      }
    }
    assertTrue(shows("/work/a") && shows("is replaced"))
    compose.onNode(hasText("Save")).performClick()
    compose.waitForIdle()
    assertTrue(shows("Path leaves the workspace") && shows("Nothing was written"))
    compose.onNode(hasSetTextAction()).performTextReplacement("docs/plan.md")
    compose.onNode(hasText("Save again")).performClick()
    compose.waitForIdle()
    assertTrue(shows("/work/b") && !shows("/work/a"))
    compose.onNode(hasText("Save again")).performClick()
    compose.waitForIdle()
    assertTrue(shows("Plan saved to workspace") && shows("docs/plan.md"))
    assertEquals(listOf("/work/a" to "plan.md", "/work/a" to "docs/plan.md", "/work/b" to "docs/plan.md").map { Triple(it.first, it.second, "# Plan\n\nShip it\n") }, asked)
  }

  @Test
  fun aSaveCanBeCancelledOnlyUntilItIsSentAndItsOutcomeStaysUntilClosed() {
    var closed = 0
    val write = Write()
    compose.setContent { FastThemeProvider { SavePlan(plan, { SavePlace.Folder("/work/a") }, { _, _, _ -> write }, { closed++ }) } }
    compose.onNode(hasText("Save")).performClick()
    compose.waitForIdle()
    assertTrue(shows("Nothing has been sent") && shows("Cancel"))
    write.state.value = FileWriteState.Sent
    compose.waitForIdle()
    assertFalse(shows("Cancel") || shows("Close"))
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    assertEquals(0, closed)
    write.state.value = FileWriteState.Ended(FileSave.Unconfirmed)
    compose.waitForIdle()
    assertTrue(shows("may have been written"))
    compose.onNode(hasText("Close")).performClick()
    assertEquals(1, closed)
  }

  @Test
  fun aSaveThatCannotWorkSaysWhy() {
    compose.setContent { FastThemeProvider { SavePlan(plan, { SavePlace.NotPermitted }, { _, _, _ -> Write() }, {}) } }
    assertTrue(shows("may not write files on the host") && !shows("Cancel"))
  }

  @Test
  fun aReplyTooLongForOneHandOffIsSharedAsAFileAndAnyShareFitsInOne() {
    var text by mutableStateOf("x".repeat(100_000))
    compose.setContent {
      FastThemeProvider { Transcript(listOf(AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), null, false)), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }), rememberTranscriptHandle(), Modifier) }
    }
    fun share(): Intent {
      compose.onNode(hasContentDescription("Share response")).performClick()
      compose.waitUntil(5_000) { shadowOf(compose.activity).peekNextStartedActivity() != null }
      return shadowOf(compose.activity).nextStartedActivity
    }
    fun Intent.target() = getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
    fun Intent.handedOver() = Parcel.obtain().let { parcel -> writeToParcel(parcel, 0); parcel.dataSize().also { parcel.recycle() } }
    val message = share()
    assertEquals(text, message.target().getStringExtra(Intent.EXTRA_TEXT))
    assertEquals(text, message.target().clipData!!.getItemAt(0).text.toString())
    assertTrue("${message.handedOver()} bytes", message.handedOver() in 400_000..600_000)

    text = "line of a very long reply\n".repeat(40_000)
    compose.waitForIdle()
    val file = share()
    val uri = file.target().getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
    assertEquals(text, compose.activity.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
    assertTrue(file.handedOver() < 10_000)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun aReaderDeepInsideATallBlockStaysOnItsLineWhenTheReplyFinishes() {
    val code = List(1_000) { "val line$it = $it" }.joinToString("\n")
    val text = "Before\n\n```\n$code\n```\n\nAfter"
    fun reply(streaming: Boolean) = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), MarkdownParser.parse(text), streaming)
    var rows by mutableStateOf<List<FeedRow>>(listOf(reply(true)))
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> })
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.height(600.dp))
      }
    }
    compose.waitForIdle()
    val tall = compose.runOnIdle { runBlocking { handle.list.scrollToItem(1) }; handle.list.layoutInfo.visibleItemsInfo.first { it.index == 1 }.size }
    compose.runOnIdle { runBlocking { handle.list.scrollToItem(1, tall / 2) } }
    compose.waitForIdle()
    fun topLine(): Int {
      val node = compose.onAllNodes(hasText("val line", substring = true)).fetchSemanticsNodes().filter { it.boundsInRoot.bottom > 1f }.minBy { it.boundsInRoot.top }
      val layouts = ArrayList<TextLayoutResult>()
      node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
      val line = layouts[0].getLineForVerticalPosition(-node.positionInRoot.y)
      return layouts[0].layoutInput.text.lines()[line].substringAfter("line").substringBefore(' ').toInt()
    }
    val before = topLine()
    assertTrue("$before", before in 300..700)
    rows = listOf(reply(false))
    compose.waitForIdle()
    assertEquals(before.toDouble(), topLine().toDouble(), 2.0)
  }

  @Test
  fun aCutCodeBlockScrollsSidewaysAsOne() {
    val code = List(300) { if (it == 0) "wide ".repeat(60) else "val line$it = $it" }.joinToString("\n")
    val text = "```\n$code\n```"
    val row = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), MarkdownParser.parse(text), false)
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(listOf<FeedRow>(row), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }), handle, Modifier.height(600.dp))
      }
    }
    compose.waitForIdle()
    fun left() = compose.onAllNodes(hasText("val line", substring = true)).fetchSemanticsNodes().map { it.positionInRoot.x }.distinct()
    val first = left().single()
    compose.onAllNodes(hasScrollAction() and hasAnyAncestor(hasScrollAction())).onLast().performTouchInput { swipeLeft() }
    compose.waitForIdle()
    val moved = left().single()
    assertTrue(moved < first)
    compose.runOnIdle { runBlocking { handle.list.scrollToItem(1) } }
    compose.waitForIdle()
    assertEquals(moved, left().single(), 1f)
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
