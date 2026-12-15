package dev.deepu.fast.app.thread

import dev.deepu.fast.app.ui.Format
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.UserMessageRow
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class TranscriptModelTest {
  private fun user(id: String, foldKey: String? = null) =
    UserMessageRow("user:$id", foldKey, 1L, MessageId(id), "hi $id", emptyList(), 1_000L, Delivery.Sent)

  private fun assistant(id: String, blocks: Int, revision: Long, streaming: Boolean = true) =
    AssistantMessageRow(
      "assistant:$id",
      null,
      revision,
      MessageId(id),
      List(blocks) { MdParagraph(MdInline("block $it", emptyList())) },
      streaming,
    )

  @Test
  fun streamingTailUpdateMatchesFullBuildAndReusesPrefix() {
    val fold = RunFoldRow("run-fold:r1", null, 1L, RunId("r1"), FoldKind.Worked, 0L, 10L, 1, 0)
    val hidden = user("u0", foldKey = "run-fold:r1")
    val u1 = user("u1")
    val a1 = assistant("a1", blocks = 2, revision = 10L)
    val initialRows: List<FeedRow> = listOf(fold, hidden, u1, a1)
    val model1 = TranscriptModel.build(initialRows, emptySet())

    assertSame(model1, TranscriptModel.build(initialRows, emptySet(), model1))

    val a1Next = assistant("a1", blocks = 3, revision = 11L)
    val nextRows: List<FeedRow> = listOf(fold, hidden, u1, a1Next)
    val incremental = TranscriptModel.build(nextRows, emptySet(), model1)
    val full = TranscriptModel.build(nextRows, emptySet())

    assertEquals(full.count, incremental.count)
    assertEquals(full.rows, incremental.rows)
    for (i in 0 until full.count) {
      assertEquals(full.keyOf(i), incremental.keyOf(i))
      assertEquals(full.contentTypeOf(i), incremental.contentTypeOf(i))
      assertEquals(full.rowIndexOf(i), incremental.rowIndexOf(i))
    }

    val expanded = TranscriptModel.build(nextRows, setOf("run-fold:r1"), incremental)
    val expandedFull = TranscriptModel.build(nextRows, setOf("run-fold:r1"))
    assertEquals(expandedFull.count, expanded.count)
    assertEquals(expandedFull.rows, expanded.rows)
  }

  @Test
  fun formatMessageTimeHandles12And24HourAndCrossYear() {
    val zone = ZoneId.systemDefault()
    val now = ZonedDateTime.of(2026, 12, 15, 14, 5, 0, 0, zone).toInstant().toEpochMilli()
    val sameDayMidnight = ZonedDateTime.of(2026, 12, 15, 0, 7, 0, 0, zone).toInstant().toEpochMilli()
    val sameDayNoon = ZonedDateTime.of(2026, 12, 15, 12, 30, 0, 0, zone).toInstant().toEpochMilli()
    val sameYear = ZonedDateTime.of(2026, 3, 4, 15, 9, 0, 0, zone).toInstant().toEpochMilli()
    val priorYear = ZonedDateTime.of(2025, 11, 2, 9, 45, 0, 0, zone).toInstant().toEpochMilli()

    assertEquals("12:07", Format.messageTime(sameDayMidnight, now, is24Hour = false))
    assertEquals("0:07", Format.messageTime(sameDayMidnight, now, is24Hour = true))
    assertEquals("12:30", Format.messageTime(sameDayNoon, now, is24Hour = false))
    assertEquals("3/4 3:09", Format.messageTime(sameYear, now, is24Hour = false))
    assertEquals("3/4 15:09", Format.messageTime(sameYear, now, is24Hour = true))
    assertEquals("11/2/2025 9:45", Format.messageTime(priorYear, now, is24Hour = false))
  }
}
