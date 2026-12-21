package dev.deepu.fast.core.present

import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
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

  private fun message(thread: String, status: ReceiptStatus) = Receipt(OperationId("op-$thread-$status"), ThreadId(thread), OperationKind.Message("m-$thread", "hi", MessageShown(MessageId("m-$thread"), "hi", emptyList(), SendTarget.Auto, 0)), status)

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
