package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

class ShellTest {
  private fun value(name: String): JsonObject = Golden.values("shell/$name").single()

  @Test
  fun snapshotThenDeltasFollowPatchAndCursorRules() {
    val state = ShellState()
    ShellReducer.apply(state, value("snapshot"))
    assertEquals(40L, state.sequence)
    assertEquals(setOf("t1"), state.threads.keys)
    ShellReducer.apply(state, value("project-updated"))
    ShellReducer.apply(state, value("thread-updated"))
    assertEquals("waiting", state.threads["t1"]!!.string("status"))
    assertTrue(state.threads["t1"]!!.obj("pendingRuntimeRequest") != null)
    ShellReducer.apply(state, value("thread-patched"))
    val patched = state.threads["t1"]!!
    assertEquals("Updated", patched.string("title"))
    assertEquals(JsonNull, patched["pendingRuntimeRequest"])
    assertEquals("waiting", patched.string("status"))
    assertEquals(43L, state.sequence)
    ShellReducer.apply(state, value("cursor"))
    assertEquals(44L, state.sequence)
    assertEquals(ShellOutcome.Ignored, ShellReducer.apply(state, value("thread-updated")))
    ShellReducer.apply(state, value("thread-removed"))
    ShellReducer.apply(state, value("project-removed"))
    assertTrue(state.threads.isEmpty() && state.projects.isEmpty())
    assertEquals(ShellOutcome.Synchronized(47), ShellReducer.apply(state, value("synchronized-through")))
    assertEquals(ShellOutcome.SnapshotRequired, ShellReducer.apply(state, value("snapshot-required")))
  }

  @Test
  fun refreshOnlySnapshotNeverReplacesMembershipOrCursor() {
    val state = ShellState()
    ShellReducer.apply(state, value("snapshot"))
    state.clearChanges()
    ShellReducer.apply(state, value("refresh-only"))
    assertEquals(40L, state.sequence)
    assertEquals(setOf("t1"), state.threads.keys)
    assertFalse(state.replaced)
  }

  @Test
  fun patchForMissingActiveThreadNeedsSnapshot() {
    val state = ShellState()
    ShellReducer.apply(state, Golden.values("shell/empty-baseline")[0])
    assertEquals(7L, state.sequence)
    assertIs<ShellOutcome.SnapshotRequired>(ShellReducer.apply(state, value("thread-patched")))
  }

  @Test
  fun archiveLocationMovesThreadOutOfTheList() {
    val state = ShellState()
    ShellReducer.apply(state, value("snapshot"))
    ShellReducer.apply(state, value("thread-archived-move"))
    assertTrue(state.threads.isEmpty())
    assertEquals(setOf("t1"), state.archived.keys)
  }

  @Test
  fun listRowsKeepSameTitledThreadsApartAndSection() {
    val state = ShellState()
    ShellReducer.apply(state, Golden.values("shell/two-projects-same-titles")[0])
    val now = Timestamps.parseMs("2026-12-15T09:00:00.000Z")!!
    val env = EnvironmentId("env1")
    val rows = state.threads.values.filter(ThreadListDeriver::isListed).map { ThreadListDeriver.row(env, "Dev", it, state.projects[it.string("projectId")], now) }.associateBy { it.ref.threadId.value }
    assertEquals(3, rows.size)
    assertEquals(RowStatus.Working, rows.getValue("t1").status)
    assertEquals(ThreadListSection.Working, rows.getValue("t1").section)
    assertEquals(RowStatus.Approval, rows.getValue("t2").status)
    assertEquals(ThreadListSection.Active, rows.getValue("t2").section)
    assertEquals("Site", rows.getValue("t2").projectTitle)
    assertEquals(ThreadListSection.Settled, rows.getValue("t3").section)
    assertEquals(rows.getValue("t1").title, rows.getValue("t2").title)
    assertEquals("Android", rows.getValue("t1").groupName)
  }

  @Test
  fun unseenCompletionFollowsTheReferenceHelper() {
    fun thread(json: String) = WireJson.parseToJsonElement(json) as JsonObject
    assertFalse(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":null}""")))
    assertTrue(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T07:00:00.000Z"}""")))
    assertFalse(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T09:00:00.000Z"}""")))
    assertTrue(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"garbage"}""")))
    assertFalse(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T07:00:00.000Z","latestRunQuiet":true}""")))
    assertFalse(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":null,"status":"completed","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T07:00:00.000Z"}""")))
    assertFalse(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"interrupted","latestRunCompletedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T07:00:00.000Z"}""")))
    assertTrue(ThreadListDeriver.unseenCompletion(thread("""{"latestRunId":"r1","status":"idle","updatedAt":"2026-12-15T08:00:00.000Z","lastVisitedAt":"2026-12-15T07:00:00.000Z"}""")))
  }

  @Test
  fun timestampsParseOffsetsAndRejectGarbage() {
    assertEquals(1_797_321_600_000L, Timestamps.parseMs("2026-12-15T08:00:00.000Z"))
    assertEquals(1_797_321_600_000L, Timestamps.parseMs("2026-12-15T09:00:00+01:00"))
    assertEquals(1_797_321_600_123L, Timestamps.parseMs("2026-12-15T08:00:00.123456Z"))
    assertNull(Timestamps.parseMs("yesterday"))
    assertEquals("2026-12-15T08:00:00.000Z", dev.deepu.fast.core.isoInstant(1_797_321_600_000L))
  }
}
