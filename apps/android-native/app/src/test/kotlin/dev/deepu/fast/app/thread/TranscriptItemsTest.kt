package dev.deepu.fast.app.thread

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdInline
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.UserMessageRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranscriptItemsTest {
  @get:Rule val compose = createComposeRule()

  private val user = UserMessageRow("user:u1", null, MessageId("u1"), "Hi", emptyList(), 0, Delivery.Sent)
  private val reply = assistant("a1", blocks = 3, streaming = true)
  private val notice = NoticeRow("notice:n1", null, ItemId("n1"), NoticeLevel.Info, "Note")
  private val rows = listOf(user, reply, notice)

  @Test
  fun visibleBlocksOfASplitRowReportTheRowsKey() {
    val items = TranscriptItems(rows, splitKey = reply.key)
    assertEquals(5, items.count)
    assertEquals(listOf("user:u1", "assistant:a1", "block:1:assistant:a1", "block:2:assistant:a1", "notice:n1"), (0 until items.count).map(items::keyOf))
    assertEquals(listOf("user:u1", "assistant:a1", "assistant:a1", "assistant:a1", "notice:n1"), (0 until items.count).map(items::rowKeyOf))
    assertEquals(listOf(null, 0, 1, 2, null), (0 until items.count).map { item -> items.piecesOf(item)?.get(items.pieceIndexOf(item))?.block })
    assertEquals(3, items.indexOfKey("block:2:assistant:a1"))
    assertEquals(4, items.indexOfKey("notice:n1"))
  }

  @Test
  fun everyOtherRowIsOneItemKeyedByItsRow() {
    val items = TranscriptItems(rows, splitKey = null)
    assertEquals(3, items.count)
    assertEquals(rows.map { it.key }, (0 until items.count).map(items::keyOf))
    assertEquals(rows.map { it.key }, (0 until items.count).map(items::rowKeyOf))
    assertEquals(2, items.indexOfKey("notice:n1"))
  }

  @Test
  fun aSplitKeyThatNamesNoSplittableRowSplitsNothing() {
    assertEquals(3, TranscriptItems(rows, splitKey = "assistant:gone").count)
    assertEquals(3, TranscriptItems(listOf(user, assistant("a1", blocks = 1, streaming = true), notice), splitKey = "assistant:a1").count)
    assertEquals(3, TranscriptItems(listOf(user, assistant("a1", blocks = null, streaming = true), notice), splitKey = "assistant:a1").count)
  }

  @Test
  fun onlyAStreamingReplyWithBlocksIsLive() {
    assertEquals("assistant:a1", TranscriptItems.streamingSplitKey(rows))
    assertNull(TranscriptItems.streamingSplitKey(listOf(user, assistant("a1", blocks = 3, streaming = false), notice)))
    assertNull(TranscriptItems.streamingSplitKey(listOf(user, assistant("a1", blocks = null, streaming = true))))
  }

  private fun assistant(id: String, blocks: Int?, streaming: Boolean): AssistantMessageRow {
    val parts: List<MdBlock>? = blocks?.let { n -> List(n) { MdParagraph(MdInline("p$it", emptyList())) } }
    return AssistantMessageRow("assistant:$id", null, MessageId(id), TextChunks.of("text"), parts, streaming)
  }

  private val promptNamedLikeABlock = UserMessageRow("reply#1", null, MessageId("reply#1"), "Hi", emptyList(), 0, Delivery.Sent)
  private val promptNamedLikeHistory = UserMessageRow("history", null, MessageId("history"), "Hi", emptyList(), 0, Delivery.Sent)
  private val liveReply = bare("reply", blocks = 3, streaming = true)
  private val hostileRows = listOf(promptNamedLikeHistory, promptNamedLikeABlock, bare("reply#2", blocks = null, streaming = false), liveReply)

  @Test
  fun splitBlocksNeverTakeARowsKey() {
    val items = TranscriptItems(hostileRows, splitKey = liveReply.key)
    val keys = (0 until items.count).map(items::keyOf)
    assertEquals(keys.toString(), keys.size, keys.toSet().size)
    assertEquals(listOf("history", "reply#1", "reply#2", "reply", "block:1:reply", "block:2:reply"), keys)
    for (item in 0 until items.count) assertEquals(keys[item], item, items.indexOfKey(keys[item]))
    assertEquals(-1, items.indexOfKey("block:9:gone"))
    assertEquals(-1, items.indexOfKey("block:x:reply"))
  }

  @Test
  fun aTranscriptWhoseIdsLookLikeItsOwnKeysComposes() {
    compose.setContent {
      FastThemeProvider {
        Transcript(
          rows = hostileRows,
          older = OlderHistory.Available,
          expanded = emptySet(),
          actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }),
          handle = rememberTranscriptHandle(),
          modifier = Modifier,
        )
      }
    }
    compose.waitForIdle()
  }

  @Test
  fun aLongFinishedReplyIsManyItemsThatAllBelongToItsRow() {
    val paragraphs = List(40) { "Paragraph $it " + "word ".repeat(40) }
    val parsed = AssistantMessageRow("assistant:big", null, MessageId("big"), TextChunks.of(paragraphs.joinToString("\n\n")), paragraphs.map { MdParagraph(MdInline(it, emptyList())) }, false)
    val plain = AssistantMessageRow("assistant:raw", null, MessageId("raw"), TextChunks.of("line of output\n".repeat(8_000)), null, false)
    val items = TranscriptItems(listOf(user, parsed, notice, plain), splitKey = null)
    val keys = (0 until items.count).map(items::keyOf)
    assertEquals(keys.size, keys.toSet().size)
    val owners = (0 until items.count).map(items::rowKeyOf)
    assertEquals(40, owners.count { it == "assistant:big" })
    assertEquals(true, owners.count { it == "assistant:raw" } >= 30)
    assertEquals(listOf("user:u1", "assistant:big", "notice:n1", "assistant:raw"), owners.distinct())
    for (item in 0 until items.count) assertEquals(keys[item], item, items.indexOfKey(keys[item]))
    for (item in 0 until items.count) assertEquals(true, TranscriptItems.isItemOf(keys[item], owners[item]))
  }

  private fun bare(id: String, blocks: Int?, streaming: Boolean): AssistantMessageRow {
    val parts: List<MdBlock>? = blocks?.let { n -> List(n) { MdParagraph(MdInline("p$it", emptyList())) } }
    return AssistantMessageRow(id, null, MessageId(id), TextChunks.of("text"), parts, streaming)
  }
}
