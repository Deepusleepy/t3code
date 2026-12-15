package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class FeedDeriverTest {
  private fun derive(name: String) = DefaultFeedDeriver().derive(FeedFixtures.load(name), null)

  private fun List<FeedRow>.keyed(key: String): FeedRow = assertNotNull(firstOrNull { it.key == key }, "no row $key in\n${describe()}")

  private fun item(id: String) = "item:visible:t1:$id"

  private fun work(id: String) = "work:visible:t1:$id"

  @Test
  fun settledTurnFoldsWorkUnderWorkedAndKeepsTheFinalAnswer() {
    val rows = derive("settled-turn.json").rows
    val visible = rows.visibleRows()
    assertEquals(listOf("user:m1", "run-fold:r1", "assistant:m3"), visible.map { it.key }, rows.describe())

    val fold = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Worked, fold.kind)
    assertNull(fold.foldKey)
    assertEquals("Worked for 2m 5s", FeedLabels.runFold(fold, 0))
    val hidden = rows.filter { it.foldKey == fold.key }
    assertEquals(fold.hiddenRowCount, hidden.size)
    assertTrue(hidden.any { it.key == "assistant:m2" }, "interim narration folds away\n${rows.describe()}")
    val commands = hidden.filterIsInstance<WorkGroupRow>().flatMap { it.entries }.filter { it.kind == WorkKind.Command }
    assertEquals(3, commands.size)
    assertTrue(commands.any { it.failed && it.exitCode == 1 })
    assertTrue(rows.none { it.key.contains(":i8") || it.key.contains(":i9") }, "todo lists and checkpoints are suppressed")

    val answer = assertIs<AssistantMessageRow>(rows.keyed("assistant:m3"))
    assertFalse(answer.streaming)
    assertEquals(MdHeading::class, answer.blocks.first()::class)
  }

  @Test
  fun liveTurnShowsWorkingFoldLiveWorkAndThinkingRow() {
    val rows = derive("live-turn.json").rows
    val fold = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Working, fold.kind)
    assertEquals("Working for 1m 30s", FeedLabels.runFold(fold, FeedFixtures.BASE_MS + 90_000))
    val group = rows.filterIsInstance<WorkGroupRow>().single()
    assertTrue(group.live)
    assertEquals("Running vp", group.summary)
    assertTrue(group.entries.last().live)
    val thinking = assertIs<ReasoningRow>(rows.last())
    assertEquals(DefaultFeedDeriver.LIVE_ACTIVITY_ROW_KEY, thinking.key)
    assertEquals("Thinking", thinking.summary)
    assertTrue(rows.indexOf(fold) < rows.indexOf(group))
    assertTrue(rows.none { it.foldKey != null }, "nothing of a live run hides yet\n${rows.describe()}")
  }

  @Test
  fun streamingAssistantReplacesTheThinkingRow() {
    val input = FeedFixtures.load("live-turn.json")
    val streaming =
      FeedFixtures.item(
        buildJsonObject {
          put("id", JsonPrimitive("i4"))
          put("runId", JsonPrimitive("r1"))
          put("type", JsonPrimitive("assistant_message"))
          put("messageId", JsonPrimitive("m2"))
          put("text", JsonPrimitive("Checks are"))
          put("streaming", JsonPrimitive(true))
          put("status", JsonPrimitive("running"))
        },
        3,
      )
    val rows = DefaultFeedDeriver().derive(input.copy(visible = input.visible + VisibleItem(FeedFixtures.THREAD, ItemId("i4"), "visible", streaming)), null).rows
    val last = assertIs<AssistantMessageRow>(rows.last())
    assertTrue(last.streaming)
    assertTrue(rows.none { it.key == DefaultFeedDeriver.LIVE_ACTIVITY_ROW_KEY })
  }

  @Test
  fun stoppedRunStaysItemizedUntilANewerRunThenFoldsAsStopped() {
    val full = FeedFixtures.load("stopped-then-new.json")
    val rows = DefaultFeedDeriver().derive(full, null).rows
    val stopped = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Stopped, stopped.kind)
    assertEquals("You stopped after 30s", FeedLabels.runFold(stopped, 0))
    assertEquals(work("i2"), rows.single { it.foldKey == stopped.key && it is WorkGroupRow }.key)
    val worked = assertIs<RunFoldRow>(rows.keyed("run-fold:r2"))
    assertEquals(FoldKind.Worked, worked.kind)
    assertEquals(listOf("user:m1", "run-fold:r1", "user:m2", "run-fold:r2", "assistant:m3"), rows.visibleRows().map { it.key }, rows.describe())

    val onlyFirst =
      full.copy(
        visible = full.visible.filter { it.item["runId"].toString().contains("r1") },
        runs = full.runs.filterKeys { it.value == "r1" },
      )
    val itemized = DefaultFeedDeriver().derive(onlyFirst, null).rows
    assertTrue(itemized.none { it is RunFoldRow }, itemized.describe())
    assertTrue(itemized.any { it.key == work("i2") && it.foldKey == null })
  }

  @Test
  fun steerSplitsTheRunIntoWorkedAndContinuedFolds() {
    val rows = derive("steer.json").rows
    val folds = rows.filterIsInstance<RunFoldRow>()
    assertEquals(listOf(FoldKind.Worked, FoldKind.Continued), folds.map { it.kind }, rows.describe())
    val continued = folds[1]
    assertTrue(continued.key.startsWith("run-fold:r1:steer:"))
    assertEquals("Continued for 1m 30s", FeedLabels.runFold(continued, 0))
    assertEquals(listOf(work("i2")), rows.filter { it.foldKey == folds[0].key }.map { it.key })
    assertEquals(listOf(work("i4")), rows.filter { it.foldKey == continued.key }.map { it.key })
    assertEquals(listOf("user:m1", folds[0].key, "user:m2", continued.key, "assistant:m3"), rows.visibleRows().map { it.key })
  }

  @Test
  fun neverFoldingItemsStayVisibleAndSuppressedItemsVanish() {
    val rows = derive("never-folds.json").rows
    val visible = rows.visibleRows()
    val fold = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(listOf(work("i2")), rows.filter { it.foldKey == fold.key }.map { it.key }, rows.describe())

    val notice = assertIs<NoticeRow>(visible.keyed(item("i3")))
    assertEquals("MCP server restarted", notice.text)
    assertEquals(NoticeLevel.Info, notice.level)
    val notification = assertIs<NoticeRow>(visible.keyed(item("i4")))
    assertEquals(NoticeLevel.Error, notification.level)
    assertEquals("Background task failed", notification.text)
    assertIs<PlanRow>(visible.keyed(item("i5")))
    val answer = assertIs<WorkGroupRow>(visible.keyed("answer:visible:t1:i6"))
    assertEquals("Which modules?\nAll", answer.entries.single().detail)
    val error = assertIs<ErrorRow>(visible.keyed(item("i8")))
    assertEquals("Connection lost", error.message)
    val compaction = assertIs<DividerRow>(visible.keyed("divider:visible:t1:i9"))
    assertEquals(DividerKind.Compaction, compaction.kind)
    assertEquals("Context compacted 549K → 16.8K tokens", compaction.label)
    val unknown = assertIs<UnsupportedRow>(visible.keyed(item("i11")))
    assertEquals("mystery_future_item", unknown.itemType)
    assertTrue(visible.any { it.key == "assistant:m2" })

    val keys = rows.map { it.key }.toSet()
    assertFalse("user:async-answer:rq9" in keys, "folded question answers do not repeat as bubbles")
    assertFalse("user:m10" in keys, "pending queued turns are suppressed")
    assertFalse("assistant:m9" in keys, "blank replies are suppressed")
    assertTrue(rows.filterIsInstance<WorkGroupRow>().flatMap { it.entries }.none { it.label.contains("Preparing workspace") })
  }

  @Test
  fun pendingRequestsBecomeApprovalAndQuestionCards() {
    val pending = derive("requests.json").pending
    assertEquals(listOf("rq1", "rq2", "rq3"), pending.map { it.requestId.value })

    val command = assertIs<ApprovalCard>(pending[0])
    assertEquals("command", command.title)
    assertEquals("Run tests?", command.detail)
    assertEquals("Touches the network", command.reason)
    assertEquals(listOf(ApprovalDecision.Accept to "Allow", ApprovalDecision.Decline to "Decline"), command.options.map { it.decision to it.label })
    assertTrue(command.supportsFeedback)

    val question = assertIs<QuestionCard>(pending[1])
    assertTrue(question.dismissible)
    assertEquals(listOf("Which OS?", "Which checks?"), question.questions.map { it.prompt })
    assertEquals("android", question.questions[0].options.single().value)
    assertTrue(question.questions[1].multiSelect)
    assertEquals(listOf("Unit", "UI"), question.questions[1].options.map { it.label })

    val edit = assertIs<ApprovalCard>(pending[2])
    assertEquals(listOf("Allow once", "Allow session", "Decline"), edit.options.map { it.label })
    assertFalse(edit.supportsFeedback)
  }

  @Test
  fun subagentsRenderAsRowsAndTheThinkingRowWaitsOnThem() {
    val rows = derive("subagents.json").rows
    val agents = rows.filterIsInstance<SubagentRow>()
    assertEquals(listOf("Code Reviewer" to SubagentStatus.Working, "tester" to SubagentStatus.Done), agents.map { it.title to it.status }, rows.describe())
    val thinking = assertIs<ReasoningRow>(rows.last())
    assertEquals("Waiting on 1 agent", thinking.summary)
  }

  @Test
  fun userRowsCarryTextAndSendTime() {
    val user = assertIs<UserMessageRow>(derive("settled-turn.json").rows.first())
    assertEquals("Fix the flaky scroll test", user.text)
    assertEquals(FeedFixtures.BASE_MS, user.sentAtEpochMs)
  }

  private fun inline(json: String) = DefaultFeedDeriver().derive(FeedFixtures.input(kotlinx.serialization.json.Json.parseToJsonElement(json).let { it as kotlinx.serialization.json.JsonObject }), null).rows

  @Test
  fun reasoningRowsCarryTheSummaryTheUiShows() {
    val settled =
      inline(
        """
        {"runs": [{"id": "r1", "ordinal": 1, "status": "completed", "startedAt": 0, "completedAt": 20}],
         "items": [
          {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
          {"id": "i2", "runId": "r1", "type": "reasoning", "text": "First thought"},
          {"id": "i3", "runId": "r1", "type": "reasoning", "text": "Second thought"},
          {"id": "i4", "runId": "r1", "type": "assistant_message", "messageId": "m2", "text": "Done"},
          {"id": "i5", "runId": "r1", "type": "reasoning", "text": "  Afterthought   with   spaces "}
         ]}
        """,
      )
    assertEquals(listOf("Thought (×2)", "Afterthought with spaces"), settled.filterIsInstance<ReasoningRow>().map { it.summary }, settled.describe())

    val live =
      inline(
        """
        {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
         "items": [
          {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
          {"id": "i2", "runId": "r1", "type": "reasoning", "status": "running", "text": "**Planning the fix**\n\nLooking at files."}
         ]}
        """,
      )
    val reasoning = live.filterIsInstance<ReasoningRow>()
    assertEquals(listOf("Planning the fix"), reasoning.filter { it.key != DefaultFeedDeriver.LIVE_ACTIVITY_ROW_KEY }.map { it.summary }, live.describe())
    assertTrue(reasoning.first().streaming)
  }
}
