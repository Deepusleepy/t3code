package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.sync.FeedInputBuilder
import dev.deepu.fast.core.sync.HistoryMerge
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import dev.deepu.fast.core.model.ApprovalCard as OldApprovalCard
import dev.deepu.fast.core.model.AssistantMessageRow as OldAssistantMessageRow
import dev.deepu.fast.core.model.DividerRow as OldDividerRow
import dev.deepu.fast.core.model.ErrorRow as OldErrorRow
import dev.deepu.fast.core.model.FeedRow as OldFeedRow
import dev.deepu.fast.core.model.NoticeRow as OldNoticeRow
import dev.deepu.fast.core.model.PlanRow as OldPlanRow
import dev.deepu.fast.core.model.QuestionCard as OldQuestionCard
import dev.deepu.fast.core.model.ReasoningRow as OldReasoningRow
import dev.deepu.fast.core.model.RunFoldRow as OldRunFoldRow
import dev.deepu.fast.core.model.SubagentRow as OldSubagentRow
import dev.deepu.fast.core.model.UnsupportedRow as OldUnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow as OldUserMessageRow
import dev.deepu.fast.core.model.WorkGroupRow as OldWorkGroupRow
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

class DeriverParityTest {
  private class Pair(val shipped: ThreadProjection, var state: ThreadState) {
    val deriver = FeedDeriver()
    val cards = RequestCards()
  }

  private var steps = 0

  private fun assertSameRows(pair: Pair, step: String) {
    val old = DefaultFeedDeriver().derive(FeedInputBuilder().build(pair.shipped), null)
    val rows = pair.deriver.derive(pair.state)
    val want = old.rows.joinToString("\n", transform = ::oldLine)
    val have = rows.joinToString("\n", transform = ::newLine)
    if (want != have) fail("$step\nold:\n$want\nnew:\n$have")
    assertEquals(rows.joinToString("\n", transform = ::newLine), FeedDeriver().derive(pair.state).joinToString("\n", transform = ::newLine), "$step incremental")
    val answerable = pair.cards.derive(pair.state, true) { null }.filter { it.answerable }.map { it.request.value }
    val oldAnswerable = old.pending.filter { (it is OldApprovalCard && it.answerable) || (it is OldQuestionCard && it.answerable) }.map { it.requestId.value }
    assertEquals(oldAnswerable, answerable, "$step answerable requests")
    steps++
  }

  private fun replay(snapshot: JsonObject, values: List<JsonObject>, name: String) {
    val pair = Pair(ShippedThreadReducer.snapshot(snapshot), decodeSnapshot(snapshot.toString()))
    assertSameRows(pair, "$name snapshot")
    values.forEachIndexed { index, value ->
      when (value.string("kind")) {
        "event" -> ShippedThreadReducer.apply(pair.shipped, value.obj("event")!!)
        "text-delta" -> ShippedThreadReducer.applyTextDelta(pair.shipped, value)
      }
      pair.state = pair.state.reduced(decodeThread(value.toString()))
      assertSameRows(pair, "$name step $index ${value.obj("event")?.string("type") ?: value.string("kind")}")
    }
  }

  @Test
  fun theTypedDeriverDescribesTheSameRowsAsTheOldOneOnEveryGoldenTrace() {
    val trace = Golden.json("trace/lifecycle")
    val values = (trace.getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    val deletion = values.indexOfFirst { it.obj("event")?.string("type") == "thread.deleted" }
    replay(trace.getValue("snapshot") as JsonObject, values.subList(0, deletion), "lifecycle")

    val chunks = (Golden.json("detail/trace-stream").getValue("chunks") as JsonArray).map { ((it as JsonObject).getValue("values") as JsonArray).map { value -> value as JsonObject } }
    replay(chunks[0].single(), chunks.drop(1).flatten(), "stream")

    val snapshot = Golden.values("detail/snapshot-bounded").single()
    val shipped = ShippedThreadReducer.snapshot(snapshot)
    val state = decodeSnapshot(snapshot.toString())
    val pair = Pair(shipped, state)
    assertSameRows(pair, "bounded snapshot")
    val page = Golden.json("detail/history-page")
    HistoryMerge.apply(shipped, page)
    pair.state = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(state, decodePage(page.toString()), state.timeline.olderCursor!!)).state
    assertSameRows(pair, "bounded history page")
    assertTrue(steps > 20, "only $steps steps compared")
  }

  @Test
  fun onTheCompactWindowTracesTheIncrementalRowsMatchAWholeDerive() {
    for (name in listOf("trace/window", "trace/window-live")) {
      val trace = Golden.json(name)
      var state = decodeSnapshot(trace.getValue("snapshot").toString())
      val deriver = FeedDeriver()
      var compared = 0
      for ((index, step) in (trace.getValue("steps") as JsonArray).withIndex()) {
        val value = (step as JsonObject)["value"] as? JsonObject
        val history = step["history"] as? JsonObject
        state =
          when {
            value != null -> state.reduced(decodeThread(value.toString()))
            history != null -> {
              val cursor = (history.getValue("cursor") as JsonPrimitive).content
              (ThreadReducer.mergeHistory(state, decodePage(history.getValue("page").toString()), cursor) as? ThreadReduction.Applied)?.state ?: state
            }
            else -> state
          }
        val rows = deriver.derive(state)
        assertEquals(rows.joinToString("\n", transform = ::newLine), FeedDeriver().derive(state).joinToString("\n", transform = ::newLine), "$name step $index")
        compared += rows.size
      }
      assertTrue(compared > 0, name)
    }
  }

  private fun oldLine(row: OldFeedRow): String {
    val key =
      when (row) {
        is OldUserMessageRow -> if (row.messageId.value.indexOf(':') < 0 && row.messageId.value != "live-activity-row" && row.messageId.value != "history") row.messageId.value else row.key
        is OldAssistantMessageRow -> if (row.messageId.value.indexOf(':') < 0 && row.messageId.value != "live-activity-row" && row.messageId.value != "history") row.messageId.value else row.key
        else -> row.key
      }
    return "${row::class.simpleName} $key ${row.foldKey} " +
      when (row) {
        is OldUserMessageRow -> "${row.text}|${row.sentAtEpochMs}|${row.attachments}"
        is OldAssistantMessageRow -> "${row.messageId.value}|${row.streaming}|${row.blocks}"
        is OldReasoningRow -> "${row.text}|${row.streaming}|${row.summary}"
        is OldRunFoldRow -> "${row.kind}|${row.startedAtEpochMs}|${row.endedAtEpochMs}|${row.hiddenRowCount}|${row.agentCount}"
        is OldWorkGroupRow -> "${row.summary}|${row.live}|${row.failed}|" + row.entries.joinToString(";") { "${it.itemId.value},${it.kind},${it.label},${it.detail},${it.live},${it.failed},${it.exitCode}" }
        is OldSubagentRow -> "${row.title}|${row.providerInstanceId}|${row.status}|${row.startedAtEpochMs}|${row.endedAtEpochMs}"
        is OldPlanRow -> "${row.streaming}|${row.blocks}"
        is OldErrorRow -> "${row.failureClass}|${row.message}|${row.atEpochMs}"
        is OldNoticeRow -> "${row.level}|${row.text}"
        is OldDividerRow -> "${row.kind}|${row.label}|${row.active}|${row.failed}"
        is OldUnsupportedRow -> "${row.itemType}|${row.title}"
      }
  }

  private fun newLine(row: FeedRow): String =
    "${row::class.simpleName} ${row.key} ${row.foldKey} " +
      when (row) {
        is UserMessageRow -> "${row.text}|${row.sentAtEpochMs}|${row.attachments.map { dev.deepu.fast.core.model.AttachmentChip(it.id, it.name, it.mimeType, it.isImage) }}"
        is AssistantMessageRow -> "${row.messageId.value}|${row.streaming}|${MarkdownParser.parse(row.text.toString())}"
        is ReasoningRow -> "${row.text}|${row.streaming}|${OldWords.say(row.summary)}"
        is RunFoldRow -> "${row.kind}|${row.startedAtEpochMs}|${row.endedAtEpochMs}|${row.hiddenRowCount}|${row.agentCount}"
        is WorkGroupRow -> "${OldWords.say(row.summary)}|${row.live}|${row.failed}|" + row.entries.joinToString(";") { "${it.itemId.value},${it.kind},${OldWords.say(it.label)},${it.detail},${it.live},${it.failed},${it.exitCode}" }
        is SubagentRow -> "${OldWords.say(row.title)}|${row.providerInstanceId}|${row.status}|${row.startedAtEpochMs}|${row.endedAtEpochMs}"
        is PlanRow -> "${row.streaming}|${MarkdownParser.parse(row.text.toString())}"
        is ErrorRow -> "${row.failureClass}|${row.message}|${row.atEpochMs}"
        is NoticeRow -> "${row.level}|${row.text}"
        is DividerRow -> "${row.kind}|${OldWords.say(row.label)}|${row.active}|${row.failed}"
        is UnsupportedRow -> "${row.itemType}|${OldWords.say(row.title)}"
      }
}
