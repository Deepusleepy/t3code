package dev.deepu.fast.app.thread

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Parcel
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.CutBlock
import dev.deepu.fast.app.ui.Evidence
import dev.deepu.fast.app.ui.MarkdownPiece
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.RawJson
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
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.ReplyPieces
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.present.WorkKind
import dev.deepu.fast.core.sidechat.ForkPoint
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }, evidence = { handle }, onRead = { opened = it })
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
  fun forkUsesTheLongPressedReplyInsteadOfTheLatestRun() {
    fun fold(id: String) = RunFoldRow("fold-$id", null, RunId(id), FoldKind.Worked, 0, 100, 1, 0, false)
    fun reply(id: String) = AssistantMessageRow(id, null, MessageId(id), TextChunks.of("Reply $id"), null, false)
    val rows = listOf(fold("first"), reply("one"), fold("last"), reply("two"))
    var fork: ForkPoint.Reply? = null
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) },
      fork = { point, preview -> fork = point; assertEquals("Reply one", preview) })
    compose.setContent { FastThemeProvider { Transcript(rows, OlderHistory.None, emptySet(), actions, rememberTranscriptHandle(), Modifier) } }
    compose.onNode(hasText("Reply one")).performTouchInput { longClick() }
    compose.onNode(hasText("Fork from reply")).performClick()
    assertEquals(ForkPoint.Reply(RunId("first")), fork)
    assertEquals(null, listOf(fold("first"), reply("one"), reply("unrelated")).replyFold(2))
  }

  @Test
  fun sentMessagesAndRepliesRenderMarkdownAndCopyTheirSource() {
    val sent = UserMessageRow("u", null, MessageId("u"), "Run **the checks**", emptyList(), 0, Delivery.Sent)
    val reply = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of("All **green**."), MarkdownParser.parse("All **green**."), false)
    compose.setContent { FastThemeProvider { Transcript(listOf(sent, reply), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }), rememberTranscriptHandle(), Modifier) } }
    compose.onNode(hasText("Run the checks")).assertExists()
    compose.onNode(hasText("All green.")).assertExists()
    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
    compose.onNode(hasText("Copy message")).assertDoesNotExist()
    val copied = listOf("Run the checks", "All green.").map { rendered ->
      compose.onNode(hasText(rendered)).performTouchInput { longClick() }
      compose.onNode(hasText("Copy message")).performClick()
      compose.waitForIdle()
      clipboard.primaryClip!!.getItemAt(0).text.toString()
    }
    assertEquals(listOf(sent.text, reply.text.toString()), copied)
  }

  @Test
  fun expandedPromptsKeepUnsafeMarkdownPlainAndCopyAllOfTheSource() {
    val fence = "```kt\nval answer = 42\n```\n"
    val padding = "context ".repeat(100)
    val wide = "|" + " cell |".repeat(80) + "\n|" + " --- |".repeat(80) + "\n| value |"
    val continuation = "- item\n\u00a0" + ">".repeat(32) + padding
    val links = "[".repeat(32) + "x" + "](x)".repeat(32) + padding
    var text by mutableStateOf(fence + padding)
    var expanded by mutableStateOf(false)
    val actions = TranscriptActions({ expanded = !expanded }, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent {
      FastThemeProvider {
        val row = UserMessageRow("u", null, MessageId("u"), text, emptyList(), 0, Delivery.Sent)
        Transcript(listOf(row), OlderHistory.None, if (expanded) setOf("u") else emptySet(), actions, rememberTranscriptHandle(), Modifier)
      }
    }
    compose.onNode(hasText("Show full message")).performClick()
    compose.onNode(hasContentDescription("Copy code")).assertExists()
    compose.onNode(hasText("Show less")).performClick()
    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
    for (source in listOf(fence + "x".repeat(100_000), "> ".repeat(32) + padding, "- ".repeat(32) + padding, wide, links, continuation)) {
      text = source
      if (source == links || source == continuation) compose.onNode(hasText(source.take(700))).assertExists()
      compose.onNode(hasText("Show full message")).performClick()
      assertTrue("Missing plain source for ${source.take(20)}", shows(source))
      compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick) and hasAnyDescendant(hasText("Show less"))).performSemanticsAction(SemanticsActions.OnLongClick)
      compose.onNode(hasText("Copy message")).performClick()
      assertEquals(source, clipboard.primaryClip!!.getItemAt(0).text.toString())
      compose.onNode(hasText("Show less")).performClick()
      compose.onNode(hasText("Show full message")).assertExists()
    }
  }

  @Test
  fun aQuotedTableKeepsItsLastRowWhileTheNextQuoteMarkerStreamsIn() {
    val prefix = "Context ".repeat(70) + "\n\n> | Name | Time |\n> | --- | --- |\n> | First | 1 |\n"
    fun reply(tail: String, streaming: Boolean = true): AssistantMessageRow {
      val text = TextChunks.of(prefix).append(tail)
      return AssistantMessageRow("a", null, MessageId("a"), text, MarkdownParser.parse(text.toString()), streaming)
    }
    var row by mutableStateOf(reply(""))
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent { FastThemeProvider { Transcript(listOf(row), OlderHistory.None, emptySet(), actions, rememberTranscriptHandle(), Modifier) } }
    for (tail in listOf("", ">", "> ", "> | Second | 2")) {
      row = reply(tail)
      compose.onNode(hasText("First")).assertExists()
      compose.onNode(hasText("Second")).assertDoesNotExist()
    }
    row = reply("> | Second | 2", streaming = false)
    compose.onNode(hasText("Second")).assertExists()
  }

  @Test
  fun aSplitTableAlsoWaitsForCompletionBeforeShowingItsLastRow() {
    val text = "| Name | Time |\n| --- | --- |\n" + "| row | ${"x".repeat(80)} |\n".repeat(13) + "| Partial | 2"
    val blocks = MarkdownParser.parse(text)
    val last = ReplyPieces.of(TextChunks.of(text), blocks)!!.last()
    val cut = CutBlock()
    var streaming by mutableStateOf(true)
    compose.setContent { FastThemeProvider { MarkdownPiece(blocks[last.block], Fast.theme.assistantMd, cut, streaming, last, last.slice(blocks)) } }
    compose.onNode(hasText("row")).assertExists()
    compose.onNode(hasText("Partial")).assertDoesNotExist()
    streaming = false
    compose.onNode(hasText("Partial")).assertExists()
  }

  @Test
  fun aStreamingTableRevealsEachRowAtNewlineOrCompletion() {
    val header = "Results\n\n| Name | Time |\n| --- | --- |\n| First | 1 ms |\n"
    fun reply(tail: String, streaming: Boolean = true): AssistantMessageRow {
      val text = header + tail
      return AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), MarkdownParser.parse(text), streaming)
    }
    var row by mutableStateOf(reply("| Second | 2"))
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent { FastThemeProvider { Transcript(listOf(row), OlderHistory.None, emptySet(), actions, rememberTranscriptHandle(), Modifier) } }
    compose.onNode(hasText("First")).assertExists()
    compose.onNode(hasText("Second")).assertDoesNotExist()
    row = reply("| Second | 2 ms |")
    compose.onNode(hasText("Second")).assertDoesNotExist()
    row = reply("| Second | 2 ms |\n")
    compose.onNode(hasText("Second")).assertExists()
    row = reply("| Second | 2 ms |\n  ")
    compose.onNode(hasText("Second")).assertExists()
    row = reply("| Second | 2 ms |\n| Third | 3 ms |", streaming = false)
    compose.onNode(hasText("Third")).assertExists()
  }

  @Test
  fun copyingCodeConfirmsBrieflyAndLeavesTheFenceOutOfTheClipboard() {
    val text = "```kt\nval answer = 42\n```\n".repeat(2)
    val row = UserMessageRow("u", null, MessageId("u"), text, emptyList(), 0, Delivery.Sent)
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent { FastThemeProvider { Transcript(listOf(row), OlderHistory.None, emptySet(), actions, rememberTranscriptHandle(), Modifier) } }
    compose.onAllNodes(hasText("Kotlin")).assertCountEquals(2)
    compose.onAllNodes(hasContentDescription("Copy code"))[0].performClick()
    compose.onNode(hasContentDescription("Copy code")).assertExists()
    compose.onNode(hasText("Copied") and hasContentDescription("Copied")).assertExists()
    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
    assertEquals("val answer = 42", clipboard.primaryClip!!.getItemAt(0).text.toString().trimEnd())
    compose.mainClock.advanceTimeBy(1_500)
    clipboard.clearPrimaryClip()
    compose.onNode(hasContentDescription("Copied")).performSemanticsAction(SemanticsActions.OnClick)
    compose.waitForIdle()
    assertEquals("val answer = 42", clipboard.primaryClip!!.getItemAt(0).text.toString().trimEnd())
    compose.mainClock.advanceTimeBy(1_000)
    compose.onNode(hasContentDescription("Copied")).assertExists()
    compose.mainClock.advanceTimeBy(1_100)
    compose.onAllNodes(hasContentDescription("Copy code")).assertCountEquals(2)
    compose.onNode(hasText("Copied")).assertDoesNotExist()
  }

  @Test
  fun aRunningCommandDrawsItsLastLinesAndOpensOrCopiesAllOfThemKeepingTheCopyOutOfThePreview() {
    val handle = Handle()
    var opened: Reading? = null
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }, evidence = { handle }, onRead = { opened = it })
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
      TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }, evidence = { opened ->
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

  @Test
  fun aReplyTooLongForOneHandOffIsSharedAsAFileAndAnyShareFitsInOne() {
    var text by mutableStateOf("x".repeat(100_000))
    compose.setContent {
      FastThemeProvider { Transcript(listOf(AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), null, false)), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }), rememberTranscriptHandle(), Modifier) }
    }
    fun share(): Intent {
      compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).onLast().performSemanticsAction(SemanticsActions.OnLongClick)
      compose.onNode(hasText("Share response")).performClick()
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

    fun Uri.read() = compose.activity.contentResolver.openInputStream(this)!!.use { it.readBytes().decodeToString() }
    val first = text
    text = "a later and more private reply\n".repeat(5_000)
    compose.waitForIdle()
    val later = share().target().getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
    assertEquals(first, uri.read())
    assertEquals(text, later.read())

    Settings.Global.putInt(compose.activity.contentResolver, Settings.Global.BOOT_COUNT, 7)
    val afterRestart = share().target().getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
    assertEquals(text, afterRestart.read())
    assertEquals(1, compose.activity.cacheDir.resolve("shared").walk().count { it.isFile })
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun aReaderDeepInsideATallBlockStaysOnItsLineWhenTheReplyFinishes() {
    val code = List(1_000) { "val line$it = $it" }.joinToString("\n")
    val text = "Before\n\n```\n$code\n```\n\nAfter"
    fun reply(streaming: Boolean) = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), MarkdownParser.parse(text), streaming)
    var rows by mutableStateOf<List<FeedRow>>(listOf(reply(true)))
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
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
        Transcript(listOf<FeedRow>(row), OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }), handle, Modifier.height(600.dp))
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

  private fun turns(count: Int, reply: (Int) -> String): List<FeedRow> =
    List(count) { n ->
      val text = reply(n)
      listOf(UserMessageRow("u$n", null, MessageId("u$n"), "Go on", emptyList(), 0, Delivery.Sent), AssistantMessageRow("a$n", null, MessageId("a$n"), TextChunks.of(text), MarkdownParser.parse(text), false))
    }.flatten()

  @Test
  fun olderHistoryIsAskedForMessagesAheadHoweverManyPartsTheyHave() {
    val rows = turns(4) { List(20) { "Paragraph $it " + "word ".repeat(30).trim() }.joinToString("\n\n") }
    var asked = 0
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, { asked++ }, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.Available, emptySet(), actions, handle, Modifier.height(600.dp))
      }
    }
    compose.waitForIdle()
    assertEquals("opening at the end asks for nothing", 0, asked)
    val secondReply = 1 + TranscriptItems(rows, null).indexOfKey("a1")
    compose.runOnIdle { runBlocking { handle.list.scrollToItem(secondReply + 5) } }
    compose.waitForIdle()
    assertEquals(1, asked)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun tablesAReaderPassedCanBeForgottenWhileTheThreadStaysOpen() {
    fun text(n: Int) = "| Name | What |\n| - | - |\n" + List(40) { "| cell $n.$it | reads the file |" }.joinToString("\n")
    fun rowsParsedOnlyAt(at: Int): List<FeedRow> = List(40) { n -> AssistantMessageRow("a$n", null, MessageId("a$n"), TextChunks.of(text(n)), if (n == at) MarkdownParser.parse(text(n)) else null, false) }
    var rows by mutableStateOf(rowsParsedOnlyAt(-1))
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }), handle, Modifier.height(600.dp))
      }
    }
    val tables =
      List(40) { n ->
        rows = rowsParsedOnlyAt(n)
        compose.waitForIdle()
        compose.runOnIdle { runBlocking { handle.list.scrollToItem(TranscriptItems(rows, null).indexOfKey("a$n")) } }
        compose.waitForIdle()
        WeakReference((rows[n] as AssistantMessageRow).blocks!!.single())
      }
    repeat(5) { System.gc() }
    val kept = tables.count { it.get() != null }
    assertTrue("$kept of 40 tables are kept", kept < 10)
  }

  @Test
  fun aReaderKeepsTheirPlaceWhenLongRepliesAreParsedAroundThem() {
    val text = List(120) { "Paragraph $it " + "word ".repeat(60).trim() }.joinToString("\n\n")
    fun reply(id: String, parsed: Boolean) = AssistantMessageRow(id, null, MessageId(id), TextChunks.of(text), if (parsed) MarkdownParser.parse(text) else null, false)
    var rows by mutableStateOf<List<FeedRow>>(listOf(reply("a", false), reply("b", false)))
    lateinit var handle: TranscriptHandle
    val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ToolEvidenceUiTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val app = AppRig(compose)

  @Test
  fun aToolArgumentEndingInANewlineOpensWithoutAnExtraPreviewRow() {
    val ref = app.pair()
    val thread = app.core.thread(ref)
    try {
      val input = RawJson("""{"note":"first\nlast\n"}""")
      val tool = EvidenceRef(EvidenceKind.Tool, 1_000, fetches = false, running = true, local = input)
      val row = WorkEntry(ItemId("tool"), WorkKind.Tool, FeedLabel.Said("Write"), null, live = true, failed = false, exitCode = null, evidence = tool)
      val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, ref.environmentId, { Modifier }, { AuthorLine("", null) }, evidence = thread::evidence)
      compose.setContent { FastThemeProvider { Evidence(row, tool, "Write", actions) } }
      app.waitFor("note:\nfirst\nlast")
    } finally {
      thread.close()
    }
  }
}
