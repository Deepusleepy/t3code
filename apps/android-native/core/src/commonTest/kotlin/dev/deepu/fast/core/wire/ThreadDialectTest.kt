package dev.deepu.fast.core.wire

import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.deepu.fast.core.testing.replacing
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class ThreadDialectTest {
  private val forms = listOf("ids", "turn-items", "deduped", "all")

  @Test
  fun everyLosslessFormDecodesToTheSameWindow() {
    val plain = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    for (form in forms) {
      val decoded = decodeSnapshot(Golden.wire("dialect/thread-$form"))
      assertSameThread(plain, decoded, form)
      assertEquals(plain, decoded, form)
    }
  }

  @Test
  fun insignificantWhitespaceChangesOnlyRawToolInput() {
    for (form in forms + "plain") {
      val compact = decodeSnapshot(Golden.wire("dialect/thread-$form"))
      val spaced = decodeSnapshot(Golden.text("dialect/thread-$form"))
      assertEquals(compact.timeline, spaced.timeline, form)
      assertEquals(compact.messages, spaced.messages, form)
      assertEquals(compact.items.toMap().filterValues { it !is TurnItem.DynamicTool }, spaced.items.toMap().filterValues { it !is TurnItem.DynamicTool }, form)
    }
  }

  @Test
  fun windowHoldsEachRecordOnceAndRowsAsReferences() {
    val state = decodeSnapshot(Golden.wire("dialect/thread-all"))
    assertEquals(Seq(90), state.cursor)
    assertEquals("cursor-1", state.timeline.olderCursor)
    assertEquals(29, state.watermark)
    val rows = state.timeline.refs()
    assertEquals(28, rows.size)
    assertEquals(Visibility.Inherited, rows.first().visibility)
    assertEquals("Earlier, in the parent thread.", assertIs<TurnItem.AssistantMessage>(state.item(rows.first())).text.toString())
    assertNull(state.items["i-parent"])
    assertEquals(28, state.items.size)
    assertTrue(rows.none { it.item.value == "i-retained" })
    assertIs<TurnItem.UserInputRequest>(state.items["i-retained"])
    assertEquals(rows.drop(1).map { it.ordinal }, rows.drop(1).map { state.item(it)!!.header.ordinal })
    assertEquals((3L..29L).toList(), rows.drop(1).map { it.ordinal })
  }

  @Test
  fun omittedBodiesComeBackFromTheRecordsThatHoldThem() {
    val state = decodeSnapshot(Golden.wire("dialect/thread-all"))
    assertEquals("Fix the scroll jank in the feed", assertIs<TurnItem.UserMessage>(state.items["i-user_message"]).text)
    val answer = assertIs<TurnItem.AssistantMessage>(state.items["i-assistant_message"])
    assertEquals(state.messages["m2"]!!.text, answer.text)
    val checkpoint = assertIs<TurnItem.Checkpoint>(state.items["i-checkpoint"])
    assertEquals(listOf("app/Feed.kt", "app/Scroll.kt"), checkpoint.files.map { it.path })
    assertEquals(Detail.Full, checkpoint.detail)
    val subagent = assertIs<TurnItem.Subagent>(state.items["i-subagent"])
    assertEquals("Read Feed.kt and list every scroll write.", subagent.prompt)
    assertEquals("Three writes, one racing the layout pass.", subagent.result)
  }

  @Test
  fun bodiesTheServerAlwaysClipsAreMarkedClipped() {
    val state = decodeSnapshot(Golden.wire("dialect/thread-plain"))
    assertEquals(Detail.ClippedIdle, assertIs<TurnItem.CommandExecution>(state.items["i-command_execution"]).detail)
    assertEquals(Detail.ClippedIdle, assertIs<TurnItem.FileChange>(state.items["i-file_change"]).detail)
    assertEquals(Detail.ClippedIdle, assertIs<TurnItem.DynamicTool>(state.items["i-dynamic_tool"]).detail)
    assertEquals(Detail.Full, assertIs<TurnItem.Reasoning>(state.items["i-reasoning"]).detail)
  }

  @Test
  fun everyHistoryPageFormDecodesToTheSamePage() {
    val plain = decodePage(Golden.wire("dialect/history-plain"))
    for (form in listOf("ids", "deduped", "all")) assertEquals(plain, decodePage(Golden.wire("dialect/history-$form")), form)
    assertEquals(listOf("i-parent", "i-old-user", "i-old-agent", "i-old-command"), plain.rows.map { it.item.value })
    assertEquals("Where is the feed built?", assertIs<TurnItem.UserMessage>(plain.items["i-old-user"]).text)
    assertEquals("It is in FeedDeriver.", assertIs<TurnItem.Subagent>(plain.items["i-old-agent"]).result)
    assertTrue("i-parent" in plain.inherited)
    assertNull(plain.nextCursor)
  }
  @Test
  fun everyHistoryRowRestoresAnOmittedTextFromThePageMessages() {
    val page = Golden.json("dialect/history-plain")
    val items = page.getValue("items") as JsonArray
    val parentRow = (items[0] as JsonObject).replacing("item", "text", value = "").replacing("item", "textOmitted", value = true)
    val messages = page.getValue("messages") as JsonArray
    val parentMessage =
      (messages[0] as JsonObject).replacing("id", value = "m0").replacing("threadId", value = "t0").replacing("role", value = "assistant").replacing("text", value = "Earlier, in the parent thread.")
    val probe = page.replacing("items", value = JsonArray(listOf(parentRow) + items.drop(1))).replacing("messages", value = JsonArray(messages + parentMessage))
    val decoded = decodePage(probe.toString())
    assertEquals("Earlier, in the parent thread.", assertIs<TurnItem.AssistantMessage>(decoded.inherited["i-parent"]).text.toString())
  }

  @Test
  fun syntheticRowOfTheHeldThreadRestoresAnOmittedTextFromTheSnapshotMessages() {
    val plain = Golden.json("dialect/thread-plain")
    val rows = (plain.getValue("projection") as JsonObject).getValue("visibleTurnItems") as JsonArray
    val synthetic =
      (rows[3] as JsonObject)
        .replacing("visibility", value = "synthetic")
        .replacing("sourceItemId", value = "i-synthetic")
        .replacing("item", "id", value = "i-synthetic")
        .replacing("item", "ordinal", value = 30L)
        .replacing("item", "text", value = "")
        .replacing("item", "textOmitted", value = true)
    val state = decodeSnapshot(plain.replacing("projection", "visibleTurnItems", value = JsonArray(rows + synthetic)).toString())
    val ref = state.timeline.refs().single { it.item.value == "i-synthetic" }
    assertEquals(Visibility.Synthetic, ref.visibility)
    assertEquals(state.messages["m2"]!!.text.toString(), assertIs<TurnItem.AssistantMessage>(state.item(ref)).text.toString())
  }

  @Test
  fun omittedDynamicInputDefaultsOnlyWhenAbsentAcrossWindowsAndHistory() {
    for (form in forms + "plain") {
      val snapshot = Golden.wire("dialect/thread-$form")
      val input = """"input":{"path":"App.kt"},"""
      val omitted = snapshot.replace(input, "")
      assertTrue(omitted != snapshot)
      val item = assertIs<TurnItem.DynamicTool>(decodeSnapshot(omitted).items["i-dynamic_tool"])
      assertEquals("{}", item.input?.text)
      val explicit = snapshot.replace(input, "\"input\":null,")
      assertNull(assertIs<TurnItem.DynamicTool>(decodeSnapshot(explicit).items["i-dynamic_tool"]).input)
    }
    val history = Golden.json("dialect/history-plain")
    val rows = history["items"] as JsonArray
    val command = rows.last() as JsonObject
    val dynamic = command.replacing("item", "type", value = "dynamic_tool")
      .replacing("item", "toolName", value = "read").replacing("item", "input", value = null)
    val page = decodePage(history.replacing("items", value = JsonArray(rows.dropLast(1) + dynamic)).toString())
    assertEquals("{}", assertIs<TurnItem.DynamicTool>(page.items["i-old-command"]).input?.text)
  }

  @Test
  fun cachedToolsRetainExecutionStateLimitsAndWhichThreadActed() {
    val source = Golden.wire("dialect/thread-plain")
      .replace(""""thread":{""", """"thread":{"movedFrom":{"threadId":"source","environmentId":"elsewhere"},"launchedFrom":{"threadId":"launcher"},""")
      .replace(""""type":"command_execution"""", """"savedOutputPath":"/log","type":"command_execution"""")
      .replace(""""type":"dynamic_tool"""", """"outputExpired":true,"toolNonExecutionKind":"awaiting-approval","type":"dynamic_tool"""")
      .replace(""""type":"user_input_request"""", """"answeredBy":{"threadId":"answer"},"type":"user_input_request"""")
      .replace(""""type":"run_interrupt_request"""", """"stoppedBy":{"threadId":"stop"},"type":"run_interrupt_request"""")
      .replace(""""id":"q2"""", """"id":"q2","maxSelections":1""")
    val decoded = decodeSnapshot(source)
    val state = ModelBlobs.thread.decode(ModelBlobs.thread.encode(decoded))
    assertEquals(decoded, state)
    assertEquals("source", state.meta.movedFrom?.threadId?.value)
    assertEquals("launcher", state.meta.launchedFrom?.threadId?.value)
    val tool = assertIs<TurnItem.DynamicTool>(state.items["i-dynamic_tool"])
    assertTrue(tool.outputExpired && tool.header.awaitingApproval && !tool.header.declined)
    assertEquals("/log", assertIs<TurnItem.CommandExecution>(state.items["i-command_execution"]).savedOutputPath)
    val input = assertIs<TurnItem.UserInputRequest>(state.items["i-user_input_request"])
    assertEquals("answer", input.answeredBy?.threadId?.value)
    assertEquals(1, input.questions.single { it.id == "q2" }.maxSelections)
    assertEquals("stop", assertIs<TurnItem.RunInterruptRequest>(state.items["i-run_interrupt_request"]).stoppedBy?.threadId?.value)
  }
}
