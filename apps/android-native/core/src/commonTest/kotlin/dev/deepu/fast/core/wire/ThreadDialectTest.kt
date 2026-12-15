package dev.deepu.fast.core.wire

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
}
