package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.BackgroundKind
import dev.deepu.fast.core.domain.BackgroundTask
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.GuestAuthor
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LinkedSender
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.MessageSender
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.PushHookCommand
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.engine.blob.ThreadBlob
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobWriter
import dev.deepu.fast.core.present.derive.TypedFeed
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.assertSameThread
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.testing.shellValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ModelBlobsTest {
  private fun assertRoundTrips(state: ThreadState, context: String) {
    val blob = ModelBlobs.thread.encode(state)
    val back =
      try {
        ModelBlobs.thread.decode(blob)
      } catch (unreadable: BlobFormatException) {
        throw AssertionError("$context: ${unreadable.message}", unreadable)
      }
    assertSameThread(state, back, context)
    assertEquals(state.watermark, back.watermark, context)
    assertEquals(state.timeline, back.timeline, context)
    val paint = Residency.paintTail(state)
    assertSameThread(paint, ModelBlobs.thread.decode(ModelBlobs.thread.encode(paint)), "$context paint")
  }

  @Test
  fun threadRequestsKeepTheirTargetsAndRejectTheOldLayout() {
    val state = TypedFeed.inline(
      """
      {"items":[
        {"id":"a","type":"system_notice","message":"Sign in","mcpSignIn":{"server":"repo","requested":true},"providerThreadId":"pt1"},
        {"id":"b","type":"system_notice","providerThreadId":null,"message":"Other","mcpSignIn":{"server":"docs"}},
        {"id":"c","type":"link_request","reason":"Review","linkStatus":"pending","environmentId":"remote","requestedAccess":"read-only"},
        {"id":"d","type":"link_request","reason":"Old","linkStatus":"linked"}
      ]}
      """,
    )
    assertRoundTrips(state, "MCP and peer requests")
    val restored = ModelBlobs.thread.decode(ModelBlobs.thread.encode(state))
    assertEquals(McpSignIn(ThreadId("t1"), "pt1", "repo", true), (restored.items["a"] as TurnItem.SystemNotice).mcpSignIn)
    assertEquals(McpSignIn(ThreadId("t1"), null, "docs"), (restored.items["b"] as TurnItem.SystemNotice).mcpSignIn)
    assertEquals(EnvironmentId("remote"), (restored.items["c"] as TurnItem.LinkRequest).pending?.environmentId)
    assertEquals(null, (restored.items["d"] as TurnItem.LinkRequest).pending)
    assertEquals("linked", (restored.items["d"] as TurnItem.LinkRequest).linkStatus)
    assertFailsWith<BlobFormatException> { ModelBlobs.thread.decode(ThreadBlob.encode(state, 17)) }
  }

  private fun everyStep(name: String) {
    val trace = Golden.json("trace/$name")
    var state = decodeSnapshot(trace.getValue("snapshot").toString())
    assertRoundTrips(state, "$name snapshot")
    for ((index, step) in (trace.getValue("steps") as JsonArray).withIndex()) {
      val history = (step as JsonObject)["history"]?.jsonObject
      if (history == null) {
        state = state.reduced(decodeThread(step.getValue("value").toString()))
      } else {
        val cursor = history.getValue("cursor").jsonPrimitive.content
        val merged = ThreadReducer.mergeHistory(state, decodePage(history.getValue("page").toString()), cursor)
        if (merged is ThreadReduction.Applied) state = merged.state
      }
      assertRoundTrips(state, "$name step $index")
    }
  }

  @Test fun everyStepOfTheLifecycleTraceComesBackTheSame() = everyStep("lifecycle")

  @Test fun everyStepOfTheWindowTraceComesBackTheSame() = everyStep("window")

  @Test fun everyStepOfTheLiveWindowTraceComesBackTheSame() = everyStep("window-live")

  @Test
  fun whoWroteAMessageAndWhatAnApprovalWouldRunComeBackTheSame() {
    val state =
      TypedFeed.inline(
        """
        {"runs": [{"id": "r1", "ordinal": 1, "status": "running", "startedAt": 0}],
         "items": [
          {"id": "i1", "runId": "r1", "type": "user_message", "messageId": "m1", "text": "Check", "createdBy": "agent", "creationSource": "mcp", "senderThreadId": "t5", "scheduledTaskId": "task1", "linkedSender": {"environmentId": "e2", "threadId": "t6", "title": "Planner"}, "context": {"version": 1, "guest": {"guestMessageId": "g1", "name": "Ana", "text": "hi"}, "records": []}},
          {"id": "i2", "runId": "r1", "type": "approval_request", "requestId": "q1", "requestKind": "command", "prompt": "Push?", "fullAccessOverride": "provider_check", "pushHooks": {"branch": "main", "files": [".git/hooks/pre-push"], "commands": [{"name": "lint", "command": "pnpm lint"}]}}
         ]}
        """,
      )
    assertRoundTrips(state, "senders and approval context")
    val items = ArrayList<TurnItem>().also { list -> state.items.forEach(list::add) }
    val approval = items.filterIsInstance<TurnItem.ApprovalRequest>().single()
    assertEquals(PushHooks("main", listOf(".git/hooks/pre-push"), listOf(PushHookCommand("lint", "pnpm lint"))), approval.pushHooks)
    assertEquals(FullAccessOverride.ProviderCheck, approval.fullAccessOverride)
    val sender = items.filterIsInstance<TurnItem.UserMessage>().single().sender
    assertEquals(MessageSender(ThreadId("t5"), LinkedSender(EnvironmentId("e2"), ThreadId("t6"), "Planner"), "task1", GuestAuthor("Ana", "hi")), sender)
  }

  @Test
  fun aRunThatPreparesAWorktreeComesBackAsOne() {
    val state = TypedFeed.inline("""{"runs": [{"id": "r0", "ordinal": 1, "status": "interrupted", "workspacePreparation": {"type": "worktree", "baseRef": "main"}}, {"id": "r1", "ordinal": 2, "status": "running", "startedAt": 5}], "items": []}""")
    val back = ModelBlobs.thread.decode(ModelBlobs.thread.encode(state))
    assertEquals(listOf(true, false), listOf("r0", "r1").map { back.runs[it]!!.preparesWorktree })
  }

  @Test
  fun whatWaitsInTheQueueComesBackTheSame() {
    val base = TypedFeed.inline("""{"runs": [{"id": "r1", "ordinal": 1, "status": "queued"}], "items": []}""")
    val run = base.runs["r1"]!!.copy(queuePosition = 2, queueHeld = true, queuedModel = "gpt-x")
    val at = Timestamp(1_700_000_000_000)
    val messages = listOf(true to false, false to true).mapIndexed { index, (automatic, follows) -> Message(MessageId("m$index"), RunId("r1"), MessageRole.User, "Next", true, emptyList(), at, at, automatic = automatic, followsThreadModel = follows) }
    val state = base.copy(runs = base.runs.put("r1", run), messages = messages.fold(base.messages) { all, message -> all.put(message.id.value, message) })
    val back = ModelBlobs.thread.decode(ModelBlobs.thread.encode(state))
    assertEquals(run, back.runs["r1"])
    assertEquals("gpt-x", back.runs["r1"]!!.queuedModel)
    assertEquals(messages, listOf("m0", "m1").map { back.messages[it] })
  }

  @Test
  fun aHeavyThreadComesBackTheSame() {
    val plain = HeavyThread.plain()
    assertRoundTrips(decodeSnapshot(plain.toString()), "heavy plain")
    assertRoundTrips(decodeSnapshot(HeavyThread.compact(plain).toString()), "heavy compact")
  }

  @Test
  fun theShellComesBackTheSame() {
    var state = (ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state
    for (name in listOf("shell/thread-updated", "shell/thread-patched", "shell/cursor", "shell/thread-archived-move", "shell/project-updated")) {
      for (value in shellValues(name)) (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.let { state = it.state }
      assertEquals(state, ModelBlobs.shell.decode(ModelBlobs.shell.encode(state)), name)
    }
  }

  @Test
  fun aListWithEveryFieldSetRoundTripsExactly() {
    val at = { n: Long -> Timestamp(1_700_000_000_000 + n) }
    val options = dev.deepu.fast.core.domain.decodeOptions("""{"fast":false,"effort":"high"}""")
    val selection = dev.deepu.fast.core.domain.ModelSelection("codex-1", "gpt-x", options)
    val project = Project(ProjectId("p1"), "App", "/work/app", RawJson("{\"remote\":\"r\"}"), at(1), at(2), at(20), selection, "local")
    val thread =
      ThreadSummary(
        id = ThreadId("t1"),
        projectId = ProjectId("p1"),
        title = "Fix the list",
        providerInstanceId = "codex-1",
        model = "gpt-x",
        selectionInstanceId = "codex-1",
        options = options,
        lastVisitedAtKnown = false,
        runtimeMode = RuntimeMode.AutoAcceptEdits,
        interactionMode = InteractionMode.Plan,
        branch = "fix/list",
        worktreePath = "/work/app-wt",
        lineage = Lineage(ThreadId("t0"), ThreadId("t-root"), LineageKind.SideChat),
        latestRunId = RunId("r2"),
        activeRunId = RunId("r3"),
        status = RunStatus.Waiting,
        blockedOnThreadWait = true,
        latestRunRequestedAt = at(3),
        latestRunStartedAt = at(4),
        latestRunCompletedAt = at(5),
        latestRunCompletedAtKnown = false,
        latestRunQuiet = true,
        movedFrom = dev.deepu.fast.core.domain.ThreadReference(ThreadId("old"), EnvironmentId("peer"), null),
        departedTo = dev.deepu.fast.core.domain.ThreadReference(ThreadId("new"), EnvironmentId("destination"), null),
        lastResultAt = at(12),
        latestRunPermissionDenied = true,
        activityRunStartedAt = at(6),
        activityLive = false,
        lastError = "boom",
        lastErrorClass = "Provider",
        pendingRequest = PendingRequest(RuntimeRequestId("q1"), RequestKind.McpElicitation, at(7), userOnly = true, blocking = false),
        pendingGuestMessageCount = 2,
        preview = "last words",
        latestUserMessageAt = at(8),
        backgroundTasks = listOf(BackgroundTask("task-1", BackgroundKind.Subagent, "Reads the docs", ThreadId("child"), needsUser = true), BackgroundTask("task-2", BackgroundKind.Command, null, null, needsUser = false)),
        backgroundTaskNeedsUser = true,
        backgroundTaskHolds = true,
        backgroundTaskNeedsUserAt = at(21),
        latestUserAuthoredMessageAt = at(23),
        limitRecovery = """{"status":"waiting"}""",
        pullRequests = """[{"number":1}]""",
        issues = """[{"key":"ABC-123"}]""",
        runningSubagentCount = 2,
        itemCount = 41,
        createdAt = at(9),
        updatedAt = at(10),
        archivedAt = at(11),
        settledAt = at(12),
        settledOverride = SettledOverride.Settled,
        unsettledAt = at(13),
        snoozedUntil = at(14),
        snoozedAt = at(22),
        pinnedAt = at(15),
        pinOrderKey = "a0",
        activeOrderKey = "b1",
        group = ThreadGroup("g1", "Group"),
        lastVisitedAt = at(16),
        deletedAt = at(17),
        delegatedFrom = dev.deepu.fast.core.domain.ThreadReference(ThreadId("parent"), EnvironmentId("peer"), "Parent"),
        createdByProvider = true,
      )
    val older = OlderSettled(at(18), Seq(77), mapOf("p1" to 4, "p2" to 1), SettledCursor(at(19), ThreadId("t9")), LoadState.Failed("offline"))
    val state =
      ShellState(
        projects = RecordMap.empty<Project>().put("p1", project),
        threads = RecordMap.empty<ThreadSummary>().put("t1", thread),
        olderSettled = older,
        family = mapOf("t1" to LoadState.Loading),
        cursor = Seq(91),
      )
    assertEquals(
      listOf(
        "ShellState" to 5,
        "Project" to 9,
        "ThreadSummary" to 60,
        "OlderSettled" to 5,
      ),
      listOf(state, project, thread, older).map { it::class.simpleName to fieldCount(it) },
      "a new field needs a place in the stored list and a value here",
    )
    val back = ModelBlobs.shell.decode(ModelBlobs.shell.encode(state))
    assertEquals(state.copy(family = emptyMap(), olderSettled = older.copy(load = LoadState.Idle)), back)
  }

  private fun fieldCount(value: Any): Int {
    val text = value.toString()
    var depth = 0
    var fields = 0
    for (char in text) {
      when (char) {
        '(', '[', '{' -> depth++
        ')', ']', '}' -> depth--
        '=' -> if (depth == 1) fields++
      }
    }
    return fields
  }

  @Test
  fun theBasisComesBackTheSameAndNamesEveryFormItWasAskedIn() {
    for (stream in OptInStream.entries) {
      val all = OptInSet.shipped(stream)
      val basis = CacheBasis(Owner(EnvironmentId("e1"), 3), "0.9.0", 31, all, 4, 1_234_567, "log-1")
      assertEquals(basis, ModelBlobs.basis.decode(ModelBlobs.basis.encode(basis)))
      val without = basis.copy(migration = null, representation = OptIn.entries.filter { it.stream == stream }.fold(all) { set, flag -> OptInSet(set.bits and flag.bit.inv()) })
      assertEquals(without, ModelBlobs.basis.decode(ModelBlobs.basis.encode(without)))
    }
  }

  @Test
  fun aBlobCutShortOrOfAnotherFormatIsUnreadableNotWrong() {
    val state = decodeSnapshot(Golden.json("trace/window").getValue("snapshot").toString())
    val blob = ModelBlobs.thread.encode(state)
    for (length in listOf(0, 1, 3, blob.size / 2, blob.size - 1)) {
      assertFailsWith<BlobFormatException>("cut at $length") { ModelBlobs.thread.decode(Blob.adopt(blob.toByteArray().copyOf(length))) }
    }
    assertFailsWith<BlobFormatException> { ModelBlobs.thread.decode(ModelBlobs.shell.encode((ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state)) }
    val shellBlob = ModelBlobs.shell.encode((ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state).toByteArray()
    shellBlob[1] = 3
    assertFailsWith<BlobFormatException> { ModelBlobs.shell.decode(Blob.adopt(shellBlob)) }
  }

  @Test
  fun largeThreadBlobsCompressWithoutBreakingUncompressedBlobsOrCorruptionChecks() {
    val tiny = TypedFeed.inline("""{"runs": [], "items": []}""")
    val tinyRaw = ThreadBlob.encodeRaw(tiny)
    val tinyEncoded = ModelBlobs.thread.encode(tiny)
    assertTrue(tinyRaw.size < ThreadBlob.COMPRESS_MIN_BYTES)
    assertEquals(BlobWriter.MAGIC, tinyEncoded.toByteArray()[0].toInt() and 0xFF)
    assertEquals(tinyRaw.size, tinyEncoded.size)

    val heavy = decodeSnapshot(HeavyThread.plain().toString())
    val heavyRaw = ThreadBlob.encodeRaw(heavy)
    val heavyEncoded = ModelBlobs.thread.encode(heavy)
    assertSameThread(heavy, ModelBlobs.thread.decode(heavyRaw), "uncompressed legacy blob must still decode")
    assertSameThread(heavy, ModelBlobs.thread.decode(heavyEncoded), "compressed blob must round-trip")
    val encodedBytes = heavyEncoded.toByteArray()
    if ((encodedBytes[0].toInt() and 0xFF) == ThreadBlob.COMPRESSED_MAGIC) {
      assertTrue(heavyEncoded.size * 3 < heavyRaw.size, "expected >=3x compression on heavy thread: raw=${heavyRaw.size} compressed=${heavyEncoded.size}")
      for (cut in listOf(0, 1, 5, 6, encodedBytes.size / 2, encodedBytes.size - 1)) {
        assertFailsWith<BlobFormatException>("cut at $cut") { ModelBlobs.thread.decode(Blob.adopt(encodedBytes.copyOf(cut))) }
      }
      assertFailsWith<BlobFormatException>("trailing byte") { ModelBlobs.thread.decode(Blob.adopt(encodedBytes + byteArrayOf(0))) }
      val wrongFormat = encodedBytes.copyOf().also { it[1] = (ModelBlobs.FORMAT + 1).toByte() }
      assertFailsWith<BlobFormatException>("wrong format") { ModelBlobs.thread.decode(Blob.adopt(wrongFormat)) }
      val wrongSize = encodedBytes.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
      assertFailsWith<BlobFormatException>("wrong expected size") { ModelBlobs.thread.decode(Blob.adopt(wrongSize)) }
      val hugeSize = byteArrayOf(ThreadBlob.COMPRESSED_MAGIC.toByte(), ModelBlobs.FORMAT.toByte(), 0x7F, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03)
      assertFailsWith<BlobFormatException>("huge size") { ModelBlobs.thread.decode(Blob.adopt(hugeSize)) }
    }
  }
}
