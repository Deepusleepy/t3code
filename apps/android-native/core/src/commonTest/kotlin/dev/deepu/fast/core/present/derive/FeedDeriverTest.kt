package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.CallState
import dev.deepu.fast.core.present.CompactionState
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.DividerKind
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.present.WorkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class FeedDeriverTest {
  private fun derive(name: String) = FeedDeriver().derive(TypedFeed.load(name))

  private fun List<FeedRow>.keyed(key: String): FeedRow = assertNotNull(firstOrNull { it.key == key }, "no row $key in\n${describe()}")

  private fun item(id: String) = "item:local:t1:$id"

  private fun work(id: String) = "work:local:t1:$id"

  private fun fixture(name: String): JsonObject = Json.parseToJsonElement(FeedFixtures.resource(name)).jsonObject

  @Test
  fun settledTurnFoldsWorkUnderWorkedAndKeepsTheFinalAnswer() {
    val rows = derive("settled-turn.json")
    val visible = rows.visibleRows()
    assertEquals(listOf("m1", "run-fold:r1", "m3"), visible.map { it.key }, rows.describe())
    val asked = assertIs<UserMessageRow>(rows.first())
    assertEquals("Fix the flaky scroll test" to FeedFixtures.BASE_MS, asked.text to asked.sentAtEpochMs)

    val fold = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Worked, fold.kind)
    assertNull(fold.foldKey)
    assertEquals(125_000L, fold.endedAtEpochMs!! - fold.startedAtEpochMs!!)
    val hidden = rows.filter { it.foldKey == fold.key }
    assertEquals(fold.hiddenRowCount, hidden.size)
    assertTrue(hidden.any { it.key == "m2" }, "interim narration folds away\n${rows.describe()}")
    val commands = hidden.filterIsInstance<WorkGroupRow>().flatMap { it.entries }.filter { it.kind == WorkKind.Command }
    assertEquals(3, commands.size)
    assertTrue(commands.any { it.failed && it.exitCode == 1 })
    assertTrue(rows.none { it.key.contains(":i8") || it.key.contains(":i9") }, "todo lists and checkpoints are suppressed")

    val answer = assertIs<AssistantMessageRow>(rows.keyed("m3"))
    assertFalse(answer.streaming)
    assertNull(answer.blocks, "the deriver leaves parsing to the presenter's window")
    assertTrue(answer.text.toString().startsWith("#"))
  }

  @Test
  fun liveTurnShowsWorkingFoldLiveWorkAndSuppressesDuplicateThinkingUntilWorkSettles() {
    val rows = derive("live-turn.json")
    val fold = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Working, fold.kind)
    assertEquals(FeedFixtures.BASE_MS, fold.startedAtEpochMs)
    assertNull(fold.endedAtEpochMs)
    val group = rows.filterIsInstance<WorkGroupRow>().single()
    assertTrue(group.live)
    assertEquals(FeedLabel.Command("vp", CallState.Running), group.summary)
    assertTrue(group.entries.last().live)
    assertTrue(rows.none { it.key == FeedDeriver.LIVE_ACTIVITY_ROW_KEY }, "active work group suppresses duplicate Thinking row")
    assertTrue(rows.indexOf(fold) < rows.indexOf(group))
    assertTrue(rows.none { it.foldKey != null }, "nothing of a live run hides yet\n${rows.describe()}")

    val root = fixture("live-turn.json")
    val completedItems = JsonArray(root.getValue("items").jsonArray.map { elem ->
      val obj = elem.jsonObject
      if ((obj["id"] as? JsonPrimitive)?.content in setOf("i2", "i3")) JsonObject(obj + ("status" to JsonPrimitive("completed"))) else obj
    })
    val thinkingRows = FeedDeriver().derive(TypedFeed.state(JsonObject(root + ("items" to completedItems))))
    val thinking = assertIs<ReasoningRow>(thinkingRows.last())
    assertEquals(FeedDeriver.LIVE_ACTIVITY_ROW_KEY, thinking.key)
    assertEquals(FeedLabel.Thought(live = true, count = 1), thinking.summary)
  }

  @Test
  fun liveReasoningHeadingInsideWorkGroupIsPreservedAndStandaloneStreamingReasoningSuppressesDuplicateThinking() {
    val mixed =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Fix streaming"},
              {"id": "i2", "runId": "r1", "type": "command_execution", "input": "git status", "status": "completed", "exitCode": 0, "at": 1},
              {"id": "i3", "runId": "r1", "type": "reasoning", "status": "running", "text": "**Auditing scroll pipeline**\n\nInspecting layoutInfo.", "at": 2}
             ]}
            """,
          ),
        )
    val group = mixed.filterIsInstance<WorkGroupRow>().single()
    assertTrue(group.live)
    assertEquals(FeedLabel.Said("Auditing scroll pipeline"), group.summary)
    assertTrue(mixed.none { it.key == FeedDeriver.LIVE_ACTIVITY_ROW_KEY })

    val reasoningOnly =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
              {"id": "i2", "runId": "r1", "type": "reasoning", "status": "running", "text": "**Thinking through changes**\n\nDetails."}
             ]}
            """,
          ),
        )
    assertTrue(reasoningOnly.none { it.key == FeedDeriver.LIVE_ACTIVITY_ROW_KEY })
  }

  @Test
  fun streamingAssistantReplacesTheThinkingRow() {
    val root = fixture("live-turn.json")
    val streaming = buildJsonObject {
      put("id", JsonPrimitive("i4"))
      put("runId", JsonPrimitive("r1"))
      put("type", JsonPrimitive("assistant_message"))
      put("messageId", JsonPrimitive("m2"))
      put("text", JsonPrimitive("Checks are"))
      put("streaming", JsonPrimitive(true))
      put("status", JsonPrimitive("running"))
    }
    val rows = FeedDeriver().derive(TypedFeed.state(JsonObject(root + ("items" to JsonArray(root.getValue("items").jsonArray + streaming)))))
    val last = assertIs<AssistantMessageRow>(rows.last())
    assertTrue(last.streaming)
    assertTrue(rows.none { it.key == FeedDeriver.LIVE_ACTIVITY_ROW_KEY })
  }

  @Test
  fun stoppedRunStaysItemizedUntilANewerRunThenFoldsAsStopped() {
    val rows = derive("stopped-then-new.json")
    val stopped = assertIs<RunFoldRow>(rows.keyed("run-fold:r1"))
    assertEquals(FoldKind.Stopped, stopped.kind)
    assertEquals(30_000L, stopped.endedAtEpochMs!! - stopped.startedAtEpochMs!!)
    assertEquals(work("i2"), rows.single { it.foldKey == stopped.key && it is WorkGroupRow }.key)
    val worked = assertIs<RunFoldRow>(rows.keyed("run-fold:r2"))
    assertEquals(FoldKind.Worked, worked.kind)
    assertEquals(listOf("m1", "run-fold:r1", "m2", "run-fold:r2", "m3"), rows.visibleRows().map { it.key }, rows.describe())

    val root = fixture("stopped-then-new.json")
    val onlyFirst =
      JsonObject(
        root +
          mapOf(
            "items" to JsonArray(root.getValue("items").jsonArray.filter { (it.jsonObject["runId"] as? JsonPrimitive)?.content == "r1" }),
            "runs" to JsonArray(root.getValue("runs").jsonArray.filter { (it.jsonObject["id"] as JsonPrimitive).content == "r1" }),
          ),
      )
    val itemized = FeedDeriver().derive(TypedFeed.state(onlyFirst))
    assertTrue(itemized.none { it is RunFoldRow }, itemized.describe())
    assertTrue(itemized.any { it.key == work("i2") && it.foldKey == null })
  }

  @Test
  fun liveTimelineStartsAnUnreadLabelAfterADeliveredSteer() {
    val state = TypedFeed.inline(
      """
      {"runs":[{"id":"r1","ordinal":1,"status":"running","startedAt":0}],"items":[
        {"id":"i1","runId":"r1","type":"user_message","messageId":"m1","text":"First","inputIntent":"steer"},
        {"id":"i2","runId":"r1","type":"user_message","messageId":"m2","text":"Next","inputIntent":"promoted_queued_to_steer","status":"pending"},
        {"id":"i3","runId":"r1","type":"user_message","messageId":"m3","text":"Also","inputIntent":"steer","status":"pending"}
      ]}
      """.trimIndent(),
    )
    val messages = FeedDeriver().derive(state).visibleRows().filterIsInstance<UserMessageRow>()
    assertEquals(listOf(Delivery.Sent, Delivery.UnreadSteer(false), Delivery.UnreadSteer(true)), messages.map { it.delivery })
  }

  @Test
  fun steerSplitsTheRunIntoWorkedAndContinuedFolds() {
    val rows = derive("steer.json")
    val folds = rows.filterIsInstance<RunFoldRow>()
    assertEquals(listOf(FoldKind.Worked, FoldKind.Continued), folds.map { it.kind }, rows.describe())
    val continued = folds[1]
    assertTrue(continued.key.startsWith("run-fold:r1:steer:"))
    assertEquals(90_000L, continued.endedAtEpochMs!! - continued.startedAtEpochMs!!)
    assertEquals(listOf(work("i2")), rows.filter { it.foldKey == folds[0].key }.map { it.key })
    assertEquals(listOf(work("i4")), rows.filter { it.foldKey == continued.key }.map { it.key })
    assertEquals(listOf("m1", folds[0].key, "m2", continued.key, "m3"), rows.visibleRows().map { it.key })
  }

  @Test
  fun mcpNoticeRetainsTheProviderSessionAndSourceThread() {
    val state = TypedFeed.inline("""
      {"runs":[{"id":"r1","ordinal":1,"status":"running","startedAt":0}],"items":[
        {"id":"i1","runId":"r1","type":"system_notice","message":"Sign in","providerThreadId":"pt","mcpSignIn":{"server":"docs","requested":true}},
        {"id":"i2","runId":"r1","type":"system_notice","providerThreadId":null,"message":"Ready"}
      ]}
    """)
    val deriver = FeedDeriver()
    val notices = deriver.derive(state).visibleRows().filterIsInstance<NoticeRow>()
    val target = McpSignIn(ThreadId("t1"), "pt", "docs", true)
    assertEquals(target, notices.first().mcpSignIn)
    assertNull(notices.last().mcpSignIn)
    val notice = state.items["i1"] as TurnItem.SystemNotice
    for (next in listOf(target.copy(providerThreadId = "other"), null)) {
      val changed = state.copy(items = state.items.put("i1", notice.copy(mcpSignIn = next)))
      assertEquals(next, assertIs<NoticeRow>(deriver.derive(changed).keyed(item("i1"))).mcpSignIn)
    }
  }

  @Test
  fun peerRequestStopsOfferingApprovalWhenAnswered() {
    val deriver = FeedDeriver()
    fun notice(status: String) = assertIs<NoticeRow>(deriver.derive(TypedFeed.inline("""
      {"items":[{"id":"link","type":"link_request","reason":"Review changes","linkStatus":"$status","environmentId":"office"}]}
    """)).keyed(item("link")))
    assertEquals(EnvironmentId("office"), notice("pending").peerRequest?.environmentId)
    assertNull(notice("linked").peerRequest)
    assertTrue(notice("failed").text.contains("Couldn’t link"))
    assertNull(notice("failed").peerRequest)
  }

  @Test
  fun neverFoldingItemsStayVisibleAndSuppressedItemsVanish() {
    val rows = derive("never-folds.json")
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
    val answer = assertIs<WorkGroupRow>(visible.keyed("answer:local:t1:i6"))
    assertEquals("Which modules?\nAll", answer.entries.single().detail)
    val error = assertIs<ErrorRow>(visible.keyed(item("i8")))
    assertEquals("Connection lost", error.message)
    val compaction = assertIs<DividerRow>(visible.keyed("divider:local:t1:i9"))
    assertEquals(DividerKind.Compaction, compaction.kind)
    assertEquals(FeedLabel.Compaction(CompactionState.Done, 549_000, 16_800), compaction.label)
    val unknown = assertIs<UnsupportedRow>(visible.keyed(item("i11")))
    assertEquals("mystery_future_item", unknown.itemType)
    assertTrue(visible.any { it.key == "m2" })

    val keys = rows.map { it.key }.toSet()
    assertFalse("user:async-answer:rq9" in keys, "folded question answers do not repeat as bubbles")
    assertFalse("m10" in keys, "pending queued turns are suppressed")
    assertFalse("m9" in keys, "blank replies are suppressed")
    assertTrue(rows.filterIsInstance<WorkGroupRow>().flatMap { it.entries }.none { (it.label as? FeedLabel.Said)?.text?.contains("Preparing workspace") == true })
  }

  @Test
  fun subagentsRenderAsRowsAndTheThinkingRowWaitsOnThem() {
    val rows = derive("subagents.json")
    val agents = rows.filterIsInstance<SubagentRow>()
    assertEquals(listOf(FeedLabel.Said("Code Reviewer") to SubagentStatus.Working, FeedLabel.Said("tester") to SubagentStatus.Done), agents.map { it.title to it.status }, rows.describe())
    val thinking = assertIs<ReasoningRow>(rows.last())
    assertEquals(FeedLabel.WaitingOn(1), thinking.summary)
  }

  @Test
  fun reasoningRowsCarryTheSummaryTheUiShows() {
    val settled =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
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
          ),
        )
    assertEquals(listOf(FeedLabel.Thought(live = false, count = 2), FeedLabel.Said("Afterthought with spaces")), settled.filterIsInstance<ReasoningRow>().map { it.summary }, settled.describe())

    val live =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
              {"id": "i2", "runId": "r1", "type": "reasoning", "status": "running", "text": "**Planning the fix**\n\nLooking at files."}
             ]}
            """,
          ),
        )
    val reasoning = live.filterIsInstance<ReasoningRow>()
    assertEquals(listOf(FeedLabel.Said("Planning the fix")), reasoning.filter { it.key != FeedDeriver.LIVE_ACTIVITY_ROW_KEY }.map { it.summary }, live.describe())
    assertTrue(reasoning.first().streaming)
  }

  @Test
  fun messagesSomeoneElseWroteSayWhoWroteThemAndAMovedThreadShowsWhereItPickedUp() {
    val rows =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "completed", "startedAt": 0, "completedAt": 20}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "thread:import:0a1b:continue", "text": "Pick up here", "createdBy": "agent", "creationSource": "server", "linkedSender": {"environmentId": "e2", "threadId": "t9", "title": "Old home"}},
              {"id": "i2", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Mine"},
              {"id": "i3", "runId": "r1", "type": "user_message", "messageId": "m2", "text": "Check the build", "createdBy": "agent", "creationSource": "mcp", "senderThreadId": "t5"},
              {"id": "i4", "runId": "r1", "type": "user_message", "messageId": "m3", "text": "Linked ask", "createdBy": "agent", "creationSource": "mcp", "linkedSender": {"environmentId": "e2", "threadId": "t6", "title": "Planner"}},
              {"id": "i5", "runId": "r1", "type": "user_message", "messageId": "m4", "text": "Run nightly", "createdBy": "agent", "creationSource": "server", "scheduledTaskId": "task1"},
              {"id": "i6", "runId": "r1", "type": "user_message", "messageId": "scheduled-task-message:task2:1:scheduled", "text": "[Triggered by schedule task: Nightly]\n\nRun it"},
              {"id": "i7", "runId": "r1", "type": "user_message", "messageId": "m5", "text": "Tidy up", "createdBy": "agent", "creationSource": "server"},
              {"id": "i8", "runId": "r1", "type": "user_message", "messageId": "m6", "text": "Ana (guest): hi", "context": {"version": 1, "guest": {"guestMessageId": "g1", "name": "Ana", "text": "hi"}, "records": []}},
              {"id": "i9", "runId": "r1", "type": "assistant_message", "messageId": "a1", "text": "Done"}
             ]}
            """,
          ),
        )
    assertEquals(
      listOf(
        null to "Mine",
        MessageAuthor.Agent(ThreadId("t5"), null, null) to "Check the build",
        MessageAuthor.Agent(ThreadId("t6"), EnvironmentId("e2"), "Planner") to "Linked ask",
        MessageAuthor.Automation to "Run nightly",
        MessageAuthor.Automation to "Run it",
        MessageAuthor.T3Code to "Tidy up",
        MessageAuthor.Guest("Ana") to "hi",
      ),
      rows.filterIsInstance<UserMessageRow>().map { it.author to it.text },
      rows.describe(),
    )
    assertEquals(listOf(DividerKind.Handoff to FeedLabel.Stock.ThreadMoved), rows.filterIsInstance<DividerRow>().map { it.kind to it.label })
  }

  @Test
  fun filesSayWhetherTheyWereCreatedOrEditedAndCommandsUseTheProvidersDescription() {
    val settled =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "completed", "startedAt": 0, "completedAt": 20}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
              {"id": "i2", "runId": "r1", "type": "file_change", "fileName": "src/New.kt", "operation": "create"},
              {"id": "i3", "runId": "r1", "type": "command_execution", "input": "npm ci --no-audit", "description": "Install dependencies", "exitCode": 0},
              {"id": "i4", "runId": "r1", "type": "file_change", "fileName": "src/Old.kt", "changes": [{"operation": "update", "path": "src/Old.kt"}]},
              {"id": "i5", "runId": "r1", "type": "command_execution", "input": "npm test", "description": "Run the tests", "exitCode": 1},
              {"id": "i6", "runId": "r1", "type": "file_change", "fileName": "src/Moved.kt", "changes": [{"operation": "update", "path": "src/Moved.kt", "oldPath": "src/Was.kt"}]},
              {"id": "i7", "runId": "r1", "type": "assistant_message", "messageId": "m2", "text": "Done"}
             ]}
            """,
          ),
        )
    assertEquals(
      listOf(
        FeedLabel.FileChanged(true, "src/New.kt", CallState.Ran),
        FeedLabel.Described("Install dependencies", CallState.Ran),
        FeedLabel.FileChanged(false, "src/Old.kt", CallState.Ran),
        FeedLabel.Described("Run the tests", CallState.Failed),
        FeedLabel.Said("src/Moved.kt"),
      ),
      settled.filterIsInstance<WorkGroupRow>().flatMap { group -> group.entries.map { it.label } },
      settled.describe(),
    )

    val live =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
              {"id": "i2", "runId": "r1", "type": "file_change", "status": "running", "fileName": "src/New.kt", "operation": "create"}
             ]}
            """,
          ),
        )
    assertEquals(FeedLabel.FileChanged(true, "src/New.kt", CallState.Running), live.filterIsInstance<WorkGroupRow>().single().summary, live.describe())
  }

  @Test
  fun aLongReasoningRowPreviewsItsFirst600Characters() {
    val text = "a".repeat(1_000)
    val rows =
      FeedDeriver()
        .derive(
          TypedFeed.inline(
            """
            {"runs": [{"id": "r1", "ordinal": 1, "status": "completed", "startedAt": 0, "completedAt": 20}],
             "items": [
              {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Go"},
              {"id": "i2", "runId": "r1", "type": "reasoning", "text": "$text"},
              {"id": "i3", "runId": "r1", "type": "assistant_message", "messageId": "m2", "text": "Done"}
             ]}
            """,
          ),
        )
    val reasoning = rows.filterIsInstance<ReasoningRow>().single()
    assertEquals(ReasoningRow.PREVIEW_CHARS, reasoning.preview.length)
    assertEquals(1_000, reasoning.text.length)
  }

  @Test
  fun derivingTheSameStateTwiceReturnsTheSameRowInstances() {
    for (name in FIXTURES) {
      val state = TypedFeed.load(name)
      val deriver = FeedDeriver()
      val first = deriver.derive(state)
      val second = deriver.derive(state)
      assertEquals(first.size, second.size, name)
      for (i in first.indices) assertSame(first[i], second[i], "$name row ${first[i].key}")
    }
  }

  @Test
  fun aChangedItemReplacesOnlyItsOwnRowsAndKeepsEveryOtherInstance() {
    val root = fixture("steer.json")
    val deriver = FeedDeriver()
    val base = TypedFeed.state(root)
    val before = deriver.derive(base)
    val items = root.getValue("items").jsonArray
    val edited = JsonObject(items.last().jsonObject + ("text" to JsonPrimitive("A different final answer")))
    val after = deriver.derive(reusing(base, TypedFeed.state(JsonObject(root + ("items" to JsonArray(items.dropLast(1) + edited))))))
    val changed = after.indices.filter { after[it] !== before[it] }.map { after[it].key }
    assertEquals(listOf("m3"), changed, after.describe())
  }

  @Test
  fun separateEqualStatesReuseSettledRowsAcrossDistinctBlobsWithoutStalingStreamingItems() {
    val settledRoot = fixture("settled-turn.json")
    val deriver = FeedDeriver()
    val first = deriver.derive(TypedFeed.state(settledRoot))
    val second = deriver.derive(TypedFeed.state(settledRoot))
    assertEquals(first.size, second.size)
    for (i in first.indices) assertSame(first[i], second[i], "settled row ${first[i].key} should reuse across decoded blobs")

    val liveRoot = fixture("live-turn.json")
    val streamingItem = buildJsonObject {
      put("id", JsonPrimitive("i4"))
      put("runId", JsonPrimitive("r1"))
      put("type", JsonPrimitive("assistant_message"))
      put("messageId", JsonPrimitive("m2"))
      put("text", JsonPrimitive("Streaming chunk"))
      put("streaming", JsonPrimitive(true))
      put("status", JsonPrimitive("running"))
    }
    val liveWithStreaming = JsonObject(liveRoot + ("items" to JsonArray(liveRoot.getValue("items").jsonArray + streamingItem)))
    val liveDeriver = FeedDeriver()
    val liveFirst = liveDeriver.derive(TypedFeed.state(liveWithStreaming))
    val liveSecond = liveDeriver.derive(TypedFeed.state(liveWithStreaming))
    val updatedStreaming = JsonObject(streamingItem + ("text" to JsonPrimitive("Streaming chunk + more")))
    val liveThird = liveDeriver.derive(TypedFeed.state(JsonObject(liveRoot + ("items" to JsonArray(liveRoot.getValue("items").jsonArray + updatedStreaming)))))
    assertEquals("Streaming chunk", assertIs<AssistantMessageRow>(liveSecond.last()).text.toString())
    assertEquals("Streaming chunk + more", assertIs<AssistantMessageRow>(liveThird.last()).text.toString())
    assertSame(liveFirst.first(), liveSecond.first())
  }

  @Test
  fun appendsAndEditsDerivedOneAtATimeMatchAWholeDerive() {
    var state = TypedFeed.load("live-turn.json")
    val deriver = FeedDeriver()
    deriver.derive(state)
    val command = state.items.toMap().values.filterIsInstance<TurnItem.CommandExecution>().first()
    val firstId = state.timeline.refs().first().item.value
    repeat(80) { n ->
      val id = "x$n"
      val ordinal = 1_000L + n
      val item = command.copy(header = command.header.copy(id = ItemId(id), ordinal = ordinal), input = "echo $n")
      val ref = ItemRef(state.meta.id, ItemId(id), Visibility.Local, ordinal)
      val pages = state.timeline.pages
      state = state.copy(items = state.items.put(id, item), timeline = state.timeline.copy(pages = pages.dropLast(1) + pages.last().appending(ref)))
      if (n % 7 == 3) {
        val first = state.items[firstId]!!
        state = state.copy(items = state.items.put(firstId, first.withHeader(first.header.copy(title = "edit $n"))))
      }
      if (n % 11 == 5) {
        val edited = state.items[command.header.id.value]!! as TurnItem.CommandExecution
        state = state.copy(items = state.items.put(command.header.id.value, edited.copy(exitCode = n)))
      }
      assertEquals(FeedDeriver().derive(state).describeFully(), deriver.derive(state).describeFully(), "after append $n")
    }
  }

  @Test
  fun aRunningCommandsEntryStaysEqualAsItsOutputGrowsAndItsBodyIsNewOnceItSettles() {
    val state = TypedFeed.load("live-turn.json")
    val command = state.items.toMap().values.filterIsInstance<TurnItem.CommandExecution>().single()
    fun entry(status: ItemStatus, updatedAt: Long): WorkEntry {
      val item = command.copy(header = command.header.copy(status = status, updatedAt = Timestamp(updatedAt)))
      val next = state.copy(items = state.items.put(command.header.id.value, item))
      return FeedDeriver().derive(next).filterIsInstance<WorkGroupRow>().flatMap { it.entries }.single { it.itemId == command.header.id }
    }
    val running = entry(ItemStatus.Running, 5_000)
    assertEquals(running, entry(ItemStatus.Running, 9_000))
    assertTrue(running.evidence!!.fetches && running.evidence!!.running)
    val revisions = listOf(running, entry(ItemStatus.Completed, 9_000), entry(ItemStatus.Completed, 12_000)).map { it.evidence!!.revision }
    assertEquals(listOf("live", "1970-01-01T00:00:09.000Z", "1970-01-01T00:00:12.000Z"), revisions)
  }

  @Test
  fun aForksInheritedEntryKeepsTheThreadItsItemWasMadeIn() {
    val state = TypedFeed.load("live-turn.json")
    val command = state.items.toMap().values.filterIsInstance<TurnItem.CommandExecution>().single().header.id
    val inherited =
      state.copy(
        deps = state.deps.copy(inherited = state.items),
        timeline = state.timeline.copy(pages = state.timeline.pages.map { page -> Page(page.cursor, page.refs.map { if (it.item == command) it.copy(source = ThreadId("parent"), visibility = Visibility.Inherited) else it }) }),
      )
    val entry = FeedDeriver().derive(inherited).filterIsInstance<WorkGroupRow>().flatMap { it.entries }.single { it.itemId == command }
    assertEquals(ThreadId("parent"), entry.evidence!!.source)
  }

  private fun List<FeedRow>.describeFully(): String =
    joinToString("\n") { row ->
      when (row) {
        is WorkGroupRow -> "${row.key} ${row.foldKey} ${row.summary} ${row.entries}"
        is UserMessageRow -> "${row.key} ${row.foldKey} ${row.text}"
        is RunFoldRow -> "${row.key} ${row.foldKey} ${row.kind} ${row.hiddenRowCount}"
        else -> "${row::class.simpleName} ${row.key} ${row.foldKey}"
      }
    }

  private fun reusing(base: ThreadState, next: ThreadState): ThreadState {
    val items = next.items.toMap().mapValues { (id, item) -> base.items[id]?.takeIf { it == item } ?: item }
    return next.copy(items = RecordMap.owning(items))
  }

  private companion object {
    val FIXTURES = listOf("live-turn.json", "never-folds.json", "requests-retained.json", "requests.json", "settled-turn.json", "steer.json", "stopped-then-new.json", "subagents.json")
  }
}
