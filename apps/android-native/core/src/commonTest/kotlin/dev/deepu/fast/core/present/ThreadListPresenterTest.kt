package dev.deepu.fast.core.present

import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.SoloInbox
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.testing.shellValues
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalTime::class)
class ThreadListPresenterTest {
  private val env = EnvironmentId("env1")
  private val shell = applied("shell/two-projects-same-titles")
  private val now = ms("2026-12-15T09:00:00.000Z")

  private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilliseconds()

  private fun at(iso: String) = Timestamp(ms(iso))

  private fun applied(name: String): ShellState = reduced(shellValues(name))

  private fun reduced(values: List<ShellStreamValue>): ShellState {
    var state: ShellState? = null
    for (value in values) {
      val result = ShellReducer.reduce(state, value)
      if (result is ShellReduction.Applied) state = result.state
    }
    return state!!
  }

  private fun fromWire(change: (id: String, thread: JsonObject) -> JsonObject): ShellState {
    val chunk = Golden.json("shell/two-projects-same-titles")
    val values = chunk["values"] as JsonArray
    val first = values[0] as JsonObject
    val snapshot = first["snapshot"] as JsonObject
    val threads = (snapshot["threads"] as JsonArray).map { val thread = it as JsonObject; change((thread["id"] as JsonPrimitive).content, thread) }
    val edited = JsonObject(first + ("snapshot" to JsonObject(snapshot + ("threads" to JsonArray(threads)))))
    val wire = JsonObject(chunk + ("values" to JsonArray(listOf(edited) + values.drop(1))))
    return reduced(ShellStreamCodec().chunkValues(wire.toString()))
  }

  private fun JsonObject.lineage(key: String, value: JsonElement): JsonObject =
    JsonObject(this + ("lineage" to JsonObject((this["lineage"] as JsonObject) + (key to value))))

  private fun presenter() = SoloInbox(env, "Dev")

  private fun List<ThreadListRow>.row(id: String): ThreadListRow = single { it.ref.threadId.value == id }

  private fun ShellState.with(id: String, change: (ThreadSummary) -> ThreadSummary): ShellState = copy(threads = threads.put(id, change(threads[id]!!)))

  private fun message(thread: String, status: ReceiptStatus) = Receipt(OperationId("op-$thread-$status"), ThreadId(thread), OperationKind.Message("m-$thread", "hi", MessageShown(MessageId("m-$thread"), "hi", emptyList(), SendMode.Auto, 0)), status)

  @Test
  fun listRowsKeepSameTitledThreadsApartAndSection() {
    val rows = presenter().present(shell, emptyList(), now)
    assertEquals(3, rows.size)
    assertEquals(RowStatus.Working, rows.row("t1").status)
    assertEquals(ThreadListSection.Working, rows.row("t1").section)
    assertEquals(RowStatus.Approval, rows.row("t2").status)
    assertEquals(ThreadListSection.Active, rows.row("t2").section)
    assertEquals("Site", rows.row("t2").projectTitle)
    assertEquals(ThreadListSection.Settled, rows.row("t3").section)
    assertEquals(rows.row("t1").title, rows.row("t2").title)
    assertEquals("Android", rows.row("t1").groupName)
    assertEquals("Dev", rows.row("t1").environmentLabel)
    assertEquals(rows.sortedWith(compareBy({ it.section.ordinal }, { it.sortKey })), rows)
  }

  @Test
  fun unseenCompletionFollowsTheReferenceHelper() {
    val base = shell.threads["t3"]!!
    fun thread(status: RunStatus, completed: String?, visited: Timestamp, quiet: Boolean = false, run: String? = "r1", updated: String? = null) =
      base.copy(
        latestRunId = run?.let(::RunId),
        status = status,
        latestRunCompletedAt = completed?.let(::at) ?: Timestamp.None,
        latestRunCompletedAtKnown = completed != null,
        updatedAt = updated?.let(::at) ?: base.updatedAt,
        lastVisitedAt = visited,
        latestRunQuiet = quiet,
      )
    val completedAt = "2026-12-15T08:00:00.000Z"
    assertFalse(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, Timestamp.None)))
    assertTrue(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, at("2026-12-15T07:00:00.000Z"))))
    assertFalse(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, at("2026-12-15T09:00:00.000Z"))))
    assertTrue(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, Timestamp(Timestamp.MALFORMED))))
    assertFalse(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, at("2026-12-15T07:00:00.000Z"), quiet = true)))
    assertFalse(ThreadListPresenter.unseenCompletion(thread(RunStatus.Completed, completedAt, at("2026-12-15T07:00:00.000Z"), run = null)))
    assertFalse(ThreadListPresenter.unseenCompletion(thread(RunStatus.Interrupted, completedAt, at("2026-12-15T07:00:00.000Z"))))
    assertTrue(ThreadListPresenter.unseenCompletion(thread(RunStatus.Idle, null, at("2026-12-15T07:00:00.000Z"), updated = completedAt)))
  }

  @Test
  fun aSnoozedThreadWakesWithNoShellEvent() {
    val wakeAt = now + 60_000
    val snoozed = shell.with("t3") { it.copy(snoozedUntil = Timestamp(wakeAt), settledAt = Timestamp.None, settledOverride = null, lastVisitedAt = at("2026-12-15T08:59:00.000Z")) }
    val presenter = presenter()
    val before = presenter.present(snoozed, emptyList(), now)
    assertEquals(ThreadListSection.Snoozed, before.row("t3").section)
    assertEquals(wakeAt, before.row("t3").snoozedUntilEpochMs)
    assertEquals(wakeAt, presenter.nextWakeAtMs)
    assertSame(before, presenter.present(snoozed, emptyList(), now + 1_000))

    val after = presenter.present(snoozed, emptyList(), wakeAt)
    assertNotSame(before, after)
    assertEquals(RowStatus.Woke, after.row("t3").status)
    assertTrue(after.row("t3").unread)
    assertEquals(ThreadListSection.Active, after.row("t3").section)
    assertNull(after.row("t3").snoozedUntilEpochMs)
    assertNull(presenter.nextWakeAtMs)
    assertSame(before.row("t1"), after.row("t1"))
  }

  @Test
  fun aProjectRenameReachesItsRowsAndLeavesTheOthers() {
    val presenter = presenter()
    val before = presenter.present(shell, emptyList(), now)
    val projectId = before.row("t2").projectId.value
    val renamed = shell.copy(projects = shell.projects.put(projectId, shell.projects[projectId]!!.copy(title = "Website")))
    val after = presenter.present(renamed, emptyList(), now)
    assertEquals("Website", after.row("t2").projectTitle)
    for (row in before) if (row.projectId.value != projectId) assertEquals(row, after.row(row.ref.threadId.value))
  }

  @Test
  fun aThreadWithAnUnsentMessageIsListedUnderUnsentEvenWhenTheShellDoesNotHoldIt() {
    val presenter = presenter()
    val rows = presenter.present(shell, listOf(message("t1", ReceiptStatus.Failed), message("gone", ReceiptStatus.Saved), message("t2", ReceiptStatus.Accepted)), now)
    assertEquals(ThreadListSection.Unsent, rows.row("t1").section)
    assertEquals(ThreadListSection.Active, rows.row("t2").section)
    val orphan = rows.row("gone")
    assertEquals(ThreadListSection.Unsent, orphan.section)
    assertNull(orphan.title)
    assertEquals(false, orphan.onHost)
    assertEquals(true, rows.row("t1").onHost)
    assertEquals(env, orphan.ref.environmentId)
    assertEquals(4, rows.size)

    val sent = presenter.present(shell, listOf(message("t1", ReceiptStatus.Echoed)), now)
    assertEquals(3, sent.size)
    assertEquals(ThreadListSection.Working, sent.row("t1").section)
  }

  @Test
  fun anUnchangedListIsTheSameInstanceAndAChangedSummaryRebuildsOnlyItsRow() {
    val presenter = presenter()
    val first = presenter.present(shell, emptyList(), now)
    assertSame(first, presenter.present(shell, emptyList(), now))
    val retitled = shell.with("t3") { it.copy(title = "Renamed") }
    val second = presenter.present(retitled, emptyList(), now)
    assertEquals("Renamed", second.row("t3").title)
    assertSame(first.row("t1"), second.row("t1"))
    assertSame(first.row("t2"), second.row("t2"))
  }

  @Test
  fun archivedDeletedAndSubagentThreadsAreNotListed() {
    val archived = shell.with("t1") { it.copy(archivedAt = Timestamp(now)) }.with("t2") { it.copy(deletedAt = Timestamp(now)) }
    assertEquals(listOf("t3"), presenter().present(archived, emptyList(), now).map { it.ref.threadId.value })
    assertTrue(presenter().present(null, emptyList(), now).isEmpty())
  }

  private fun JsonObject.childOf(parent: String, relation: String = "subagent"): JsonObject {
    val lineage = JsonObject((this["lineage"] as JsonObject) + ("parentThreadId" to JsonPrimitive(parent)) + ("rootThreadId" to JsonPrimitive(parent)))
    val kind: Pair<String, JsonElement> = if (relation == "sideChat") "sideChat" to JsonPrimitive(true) else "relationshipToParent" to JsonPrimitive(relation)
    return JsonObject(this + ("lineage" to JsonObject(lineage + kind)))
  }

  private fun JsonObject.asking(kind: String): JsonObject =
    JsonObject(this + ("pendingRuntimeRequest" to JsonObject(mapOf("id" to JsonPrimitive("rq-$kind"), "kind" to JsonPrimitive(kind), "createdAt" to JsonPrimitive("2026-12-15T08:00:00.000Z")))))

  private fun JsonObject.field(key: String, value: String): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

  private fun JsonObject.without(key: String): JsonObject = JsonObject(this + (key to JsonNull))

  private fun statuses(change: (id: String, thread: JsonObject) -> JsonObject): Map<String, RowStatus> =
    presenter().present(fromWire(change), emptyList(), now).associate { it.ref.threadId.value to it.status }

  @Test
  fun aRequestBlocksUnlessTheHostSaysThatItIsAQuestionTheAgentWentOnWithout() {
    fun blocks(kind: String, says: Boolean?): Boolean? =
      fromWire { _, thread ->
        val asking = thread.asking(kind)
        if (says == null) asking else JsonObject(asking + ("pendingRuntimeRequest" to JsonObject(asking["pendingRuntimeRequest"] as JsonObject + ("blocking" to JsonPrimitive(says)))))
      }.threads["t1"]?.pendingRequest?.blocking
    assertEquals(listOf(true, true, false, true), listOf(blocks("user_input", null), blocks("user_input", true), blocks("user_input", false), blocks("command", false)))
  }

  @Test
  fun aParentShowsWhatItsHiddenChildAsksAsTheOfficialClientsRollItUp() {
    assertEquals(RowStatus.Working, statuses { _, thread -> thread }["t1"])
    assertEquals(mapOf("t1" to RowStatus.Approval, "t3" to RowStatus.Idle), statuses { id, thread -> if (id == "t2") thread.childOf("t1") else thread })
    assertEquals(
      RowStatus.Input,
      statuses { id, thread -> if (id == "t2") thread.childOf("t3").asking("user_input") else if (id == "t3") thread.field("latestRunRequestedAt", "2026-12-15T08:30:00.000Z") else thread }["t3"],
      "an idle coordinator that already ran after the question leaves it to the user",
    )
    assertEquals(
      RowStatus.Idle,
      statuses { id, thread -> if (id == "t2") thread.childOf("t3").asking("user_input") else thread }["t3"],
      "the host is about to wake the coordinator to answer it",
    )
    assertEquals(RowStatus.Working, statuses { id, thread -> if (id == "t2") thread.childOf("t1").asking("user_input") else thread }["t1"], "a live coordinator answers its subagent")
    assertEquals(RowStatus.Input, statuses { id, thread -> if (id == "t2") thread.childOf("t1", "sideChat").asking("user_input") else thread }["t1"], "a side chat asks its user directly")
    assertEquals(RowStatus.Working, statuses { id, thread -> if (id == "t2") thread.childOf("t1").field("creationSource", "provider") else thread }["t1"], "a provider's own subagent asks on its parent")
    assertEquals(RowStatus.Working, statuses { id, thread -> if (id == "t2") thread.childOf("t1").field("status", "idle") else thread }["t1"], "a request whose run ended can no longer be answered")
  }

  @Test
  fun aParentRowFollowsItsChildWhenOnlyTheChildChanges() {
    val asking = fromWire { id, thread -> if (id == "t2") thread.childOf("t1") else thread }
    val presenter = presenter()
    assertEquals(RowStatus.Approval, presenter.present(asking, emptyList(), now).row("t1").status)
    val answered = asking.with("t2") { it.copy(pendingRequest = null) }
    assertEquals(RowStatus.Working, presenter.present(answered, emptyList(), now).row("t1").status)
    assertEquals(RowStatus.Approval, presenter.present(answered.with("t2") { asking.threads["t2"]!! }, emptyList(), now).row("t1").status)
  }

  @Test
  fun aSnoozedParentWakesWhileItsChildAsksAndSleepsAgainOnceAnswered() {
    val asking =
      fromWire { id, thread -> if (id == "t2") thread.childOf("t1") else thread }
        .with("t1") { it.copy(pendingRequest = null, snoozedAt = Timestamp(now - 60_000), snoozedUntil = Timestamp(now + 3_600_000)) }
    val quiet = asking.with("t2") { it.copy(pendingRequest = null) }
    val presenter = presenter()
    val sections = listOf(quiet, asking, quiet).map { presenter.present(it, emptyList(), now).row("t1").section }
    assertEquals(listOf(ThreadListSection.Snoozed, ThreadListSection.Active, ThreadListSection.Snoozed), sections)
  }

  @Test
  fun aParentLeadsToTheExactChildThatAsksAndTheChildNamesItsParent() {
    val asks = ChildAsks.of(fromWire { id, thread -> if (id == "t2") thread.childOf("t1") else thread }.threads)
    val child = ThreadRef(env, ThreadId("t2"))
    assertEquals(listOf(child to ChildAsk.Approval), asks.family(env, ThreadId("t1")).asking.map { it.ref to it.ask })
    assertEquals(ThreadRef(env, ThreadId("t1")) to ChildKind.Subagent, asks.family(env, ThreadId("t2")).parent?.let { it.ref to it.kind })
    assertEquals(ThreadFamily.None, asks.family(env, ThreadId("t3")))
  }

  @Test
  fun aRowAndItsScreenAgreeOnWhatIsAskedBelowAnArchivedSubagent() {
    val asks =
      ChildAsks.of(
        fromWire { id, thread ->
          when (id) {
            "t2" -> thread.childOf("t3")
            "t3" -> thread.childOf("t1").field("archivedAt", "2026-12-15T08:00:00.000Z").without("pendingRuntimeRequest")
            else -> thread
          }
        }.threads
      )
    for (thread in listOf("t1", "t3")) assertEquals(asks.of(ThreadId(thread)), asks.family(env, ThreadId(thread)).asking.singleOrNull()?.ask, thread)
    assertNull(asks.of(ThreadId("t1")))
  }

  @Test
  fun aFinishedSubagentsOldApprovalIsNotOfferedWhenItsBackgroundTaskNeedsTheUser() {
    val asks = ChildAsks.of(fromWire { id, thread -> if (id == "t2") thread.childOf("t1") else thread }.with("t2") { it.copy(status = RunStatus.Completed, activityLive = false, backgroundTaskNeedsUser = true) }.threads)
    assertEquals(ChildAsk.Input, asks.of(ThreadId("t1")))
    assertEquals(listOf(ChildAsk.Input), asks.family(env, ThreadId("t1")).asking.map { it.ask })
  }

  @Test
  fun sideChatsAndWorkflowStepsLiveInsideTheirParentAndAreNotListed() {
    val state =
      fromWire { id, thread ->
        when (id) {
          "t1" -> thread.lineage("sideChat", JsonPrimitive(true))
          "t2" -> thread.lineage("workflowStep", JsonPrimitive(true))
          "t3" -> thread.lineage("sideChatContextThreadId", JsonPrimitive("t1"))
          else -> thread
        }
      }
    assertEquals(listOf("t3"), presenter().present(state, emptyList(), now).map { it.ref.threadId.value })
  }

  @Test
  fun anIndefiniteSnoozeShowsAsIndefiniteAndSetsNoWakeTimer() {
    val state = fromWire { id, thread -> if (id == "t3") JsonObject(thread + ("snoozedUntil" to JsonPrimitive("9999-12-31T23:59:59.000Z"))) else thread }
    val presenter = presenter()
    val row = presenter.present(state, emptyList(), now).row("t3")
    assertEquals(ThreadListSection.Snoozed, row.section)
    assertTrue(row.snoozedIndefinitely)
    assertNull(presenter.nextWakeAtMs)
  }

  @Test
  fun snoozingAnExistingQuestionStaysSnoozedUntilTimerWhileANewQuestionWakesEarly() {
    val snoozedAt = "2026-12-15T08:30:00.000Z"
    val futureWake = "2026-12-15T12:00:00.000Z"
    fun question(createdAt: String) =
      JsonObject(
        mapOf(
          "id" to JsonPrimitive("req-q"),
          "kind" to JsonPrimitive("user_input"),
          "createdAt" to JsonPrimitive(createdAt),
        )
      )
    val existingQuestion =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to kotlinx.serialization.json.JsonNull,
                "settledOverride" to kotlinx.serialization.json.JsonNull,
                "snoozedAt" to JsonPrimitive(snoozedAt),
                "snoozedUntil" to JsonPrimitive(futureWake),
                "pendingRuntimeRequest" to question(snoozedAt),
              )
          )
      }
    val beforeTimer = presenter().present(existingQuestion, emptyList(), now).row("t3")
    assertEquals(ThreadListSection.Snoozed, beforeTimer.section)
    assertEquals(ms(futureWake), beforeTimer.snoozedUntilEpochMs)

    val atTimer = presenter().present(existingQuestion, emptyList(), ms(futureWake)).row("t3")
    assertEquals(ThreadListSection.Active, atTimer.section)
    assertNull(atTimer.snoozedUntilEpochMs)

    val newerQuestion =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to kotlinx.serialization.json.JsonNull,
                "settledOverride" to kotlinx.serialization.json.JsonNull,
                "snoozedAt" to JsonPrimitive(snoozedAt),
                "snoozedUntil" to JsonPrimitive(futureWake),
                "pendingRuntimeRequest" to question("2026-12-15T08:45:00.000Z"),
              )
          )
      }
    val wokeEarly = presenter().present(newerQuestion, emptyList(), now).row("t3")
    assertEquals(ThreadListSection.Active, wokeEarly.section)
    assertEquals(RowStatus.Input, wokeEarly.status)
    assertNull(wokeEarly.snoozedUntilEpochMs)
  }

  @Test
  fun snoozeWakesOnGuestMessagesChildSignalsAndFreshFailuresNotStaleFailures() {
    val snoozedAt = "2026-12-15T08:30:00.000Z"
    val futureWake = "2026-12-15T12:00:00.000Z"

    val staleFailure =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to kotlinx.serialization.json.JsonNull,
                "settledOverride" to kotlinx.serialization.json.JsonNull,
                "latestRunId" to JsonPrimitive("r-fail"),
                "status" to JsonPrimitive("failed"),
                "latestRunCompletedAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
                "lastVisitedAt" to kotlinx.serialization.json.JsonNull,
                "snoozedAt" to JsonPrimitive(snoozedAt),
                "snoozedUntil" to JsonPrimitive(futureWake),
              )
          )
      }
    assertEquals(ThreadListSection.Snoozed, presenter().present(staleFailure, emptyList(), now).row("t3").section)

    val freshFailureVisited =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to kotlinx.serialization.json.JsonNull,
                "settledOverride" to kotlinx.serialization.json.JsonNull,
                "latestRunId" to JsonPrimitive("r-fail"),
                "status" to JsonPrimitive("failed"),
                "latestRunCompletedAt" to JsonPrimitive("2026-12-15T08:45:00.000Z"),
                "lastVisitedAt" to JsonPrimitive("2026-12-15T08:50:00.000Z"),
                "snoozedAt" to JsonPrimitive(snoozedAt),
                "snoozedUntil" to JsonPrimitive(futureWake),
              )
          )
      }
    val beforeScheduled = presenter().present(freshFailureVisited, emptyList(), now).row("t3")
    assertEquals(ThreadListSection.Active, beforeScheduled.section)
    assertEquals(RowStatus.Idle, beforeScheduled.status)
    val afterScheduled = presenter().present(freshFailureVisited, emptyList(), ms("2026-12-15T13:00:00.000Z")).row("t3")
    assertEquals(RowStatus.Idle, afterScheduled.status)
    assertFalse(afterScheduled.unread)

    val guestMessage =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to kotlinx.serialization.json.JsonNull,
                "settledOverride" to kotlinx.serialization.json.JsonNull,
                "pendingGuestMessageCount" to JsonPrimitive(1),
                "snoozedAt" to JsonPrimitive(snoozedAt),
                "snoozedUntil" to JsonPrimitive(futureWake),
              )
          )
      }
    val guestRow = presenter().present(guestMessage, emptyList(), now).row("t3")
    assertEquals(ThreadListSection.Active, guestRow.section)
    assertEquals(RowStatus.Request, guestRow.status)

    val childApproval =
      fromWire { id, thread ->
        when (id) {
          "t3" ->
            JsonObject(
              thread +
                mapOf(
                  "settledAt" to kotlinx.serialization.json.JsonNull,
                  "settledOverride" to kotlinx.serialization.json.JsonNull,
                  "snoozedAt" to JsonPrimitive(snoozedAt),
                  "snoozedUntil" to JsonPrimitive(futureWake),
                )
            )
          "t2" ->
            JsonObject(
              thread +
                mapOf(
                  "lineage" to
                    JsonObject(
                      mapOf(
                        "parentThreadId" to JsonPrimitive("t3"),
                        "relationshipToParent" to JsonPrimitive("subagent"),
                        "rootThreadId" to JsonPrimitive("t3"),
                      )
                    ),
                  "status" to JsonPrimitive("waiting"),
                  "pendingRuntimeRequest" to
                    JsonObject(
                      mapOf(
                        "id" to JsonPrimitive("req-child"),
                        "kind" to JsonPrimitive("command"),
                        "createdAt" to JsonPrimitive("2026-12-15T08:45:00.000Z"),
                      )
                    ),
                )
            )
          else -> thread
        }
      }
    assertEquals(ThreadListSection.Active, presenter().present(childApproval, emptyList(), now).row("t3").section)

    val settledWoke =
      fromWire { id, thread ->
        if (id != "t3") thread
        else
          JsonObject(
            thread +
              mapOf(
                "settledAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
                "settledOverride" to JsonPrimitive("settled"),
                "snoozedAt" to JsonPrimitive("2026-12-15T07:00:00.000Z"),
                "snoozedUntil" to JsonPrimitive("2026-12-15T08:30:00.000Z"),
                "lastVisitedAt" to JsonPrimitive("2026-12-15T07:30:00.000Z"),
              )
          )
      }
    assertEquals(RowStatus.Idle, presenter().present(settledWoke, emptyList(), now).row("t3").status)
  }
}
