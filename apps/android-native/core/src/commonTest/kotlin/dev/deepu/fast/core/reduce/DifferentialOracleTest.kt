package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ThreadEvent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.feed.TurnItemDecoder
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.sync.HistoryMerge
import dev.deepu.fast.core.sync.ShellOutcome
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.sync.Timestamps
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodePage
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import dev.deepu.fast.core.sync.ShellReducer as ShippedShellReducer
import dev.deepu.fast.core.sync.ShellState as ShippedShellState
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

/**
 * The shipped runtime is the oracle wherever it speaks the same dialect: plain snapshots, events,
 * text deltas, plain history pages and plain shell values. Both must agree after every step.
 */
class DifferentialOracleTest {
  private fun wire(status: RunStatus) = if (status == RunStatus.RolledBack) "rolled_back" else status.name.lowercase()

  private fun wire(status: ItemStatus) = status.name.lowercase()

  private fun assertAgree(shipped: ThreadProjection, state: ThreadState, step: String) {
    assertEquals(shipped.visible.map { it.sourceItemId }, state.timeline.refs().map { it.item.value }, "$step rows")
    assertEquals(shipped.runs.values.associate { it.requireString("id") to it.requireString("status") }, state.runs.toMap().mapValues { wire(it.value.status) }, "$step runs")
    assertEquals(
      shipped.messages.values.associate { it.requireString("id") to (it.requireString("text") to (it.bool("streaming") == true)) },
      state.messages.toMap().mapValues { it.value.text.toString() to !it.value.complete },
      "$step messages",
    )
    assertEquals(
      shipped.turnItems.values.associate { it.requireString("id") to (it.long("ordinal") to it.requireString("status")) },
      state.items.toMap().mapValues { it.value.header.ordinal to wire(it.value.header.status) },
      "$step items",
    )
    assertEquals(Timestamps.parseMs(shipped.updatedAt), state.activityAt.epochMs, "$step activity time")
    assertEquals(shipped.thread.string("title"), state.meta.title, "$step title")
    assertEquals(shipped.thread.string("activeProviderThreadId"), state.meta.activeProviderThreadId, "$step provider thread")
    assertEquals(Timestamps.parseMs(shipped.thread.string("lastVisitedAt")), state.meta.lastVisitedAt.takeIf { it.isPresent }?.epochMs, "$step visit")
  }

  private fun replay(snapshot: JsonObject, values: List<JsonObject>, name: String) {
    val shipped = ShippedThreadReducer.snapshot(snapshot)
    var state = decodeSnapshot(snapshot.toString())
    assertAgree(shipped, state, "$name snapshot")
    values.forEachIndexed { index, value ->
      when (value.string("kind")) {
        "event" -> ShippedThreadReducer.apply(shipped, value.obj("event")!!)
        "text-delta" -> ShippedThreadReducer.applyTextDelta(shipped, value)
      }
      state = state.reduced(decodeThread(value.toString()))
      assertAgree(shipped, state, "$name step $index ${value.obj("event")?.string("type") ?: value.string("kind")}")
    }
  }

  @Test
  fun shippedReducerAgreesOnEveryEventAndItemType() {
    val trace = Golden.json("trace/lifecycle")
    val values = (trace.getValue("steps") as JsonArray).map { (it as JsonObject).getValue("value") as JsonObject }
    val deletion = values.indexOfFirst { it.obj("event")?.string("type") == "thread.deleted" }
    replay(trace.getValue("snapshot") as JsonObject, values.subList(0, deletion), "lifecycle")
  }

  @Test
  fun shippedReducerAgreesOnAStreamedReply() {
    val chunks = (Golden.json("detail/trace-stream").getValue("chunks") as JsonArray).map { ((it as JsonObject).getValue("values") as JsonArray).map { value -> value as JsonObject } }
    replay(chunks[0].single(), chunks.drop(1).flatten(), "stream")
  }

  @Test
  fun shippedHistoryMergeAgreesOnAPlainPage() {
    val snapshot = Golden.values("detail/snapshot-bounded").single()
    val page = Golden.json("detail/history-page")
    val shipped = ShippedThreadReducer.snapshot(snapshot)
    HistoryMerge.apply(shipped, page)
    val state = decodeSnapshot(snapshot.toString())
    val merged = assertIs<ThreadReduction.Applied>(ThreadReducer.mergeHistory(state, decodePage(page.toString()), state.timeline.olderCursor!!)).state
    assertAgree(shipped, merged, "history")
    assertEquals(shipped.historyCursor.takeIf { shipped.hasMoreHistory }, merged.timeline.olderCursor)
  }

  @Test
  fun shippedDecoderAgreesOnEveryItemHeader() {
    val names = Golden.manifest().mapNotNull { it.string("name") }.filter { it.startsWith("events/B-") }
    for (name in names) {
      val value = Golden.values(name).single()
      val shipped = TurnItemDecoder.decode(value.obj("event")!!.obj("payload")!!)
      val item = assertIs<ThreadEvent.ItemUpdated>(assertIs<ThreadStreamValue.Event>(decodeThread(value.toString())).event).item
      assertEquals(shipped::class.simpleName, item::class.simpleName, name)
      assertEquals(shipped.header.id, item.header.id.value, name)
      assertEquals(shipped.header.runId, item.header.runId, name)
      assertEquals(shipped.header.nodeId, item.header.nodeId, name)
      assertEquals(shipped.header.parentItemId, item.header.parentItemId?.value, name)
      assertEquals(shipped.header.ordinal, item.header.ordinal, name)
      assertEquals(shipped.header.status.name, item.header.status.name, name)
      assertEquals(shipped.header.title, item.header.title, name)
      assertEquals(shipped.header.startedAtMs, item.header.startedAt.takeIf { it.isPresent }?.epochMs, name)
      assertEquals(shipped.header.updatedAtMs, item.header.updatedAt.takeIf { it.isPresent }?.epochMs, name)
      assertEquals(shipped.header.completedAtMs, item.header.completedAt.takeIf { it.isPresent }?.epochMs, name)
      assertEquals(shipped.header.declined, item.header.declined, name)
      assertTrue(item !is TurnItem.Unknown, name)
    }
    assertEquals(27, names.size)
  }

  @Test
  fun shippedShellReducerAgreesOnMembershipAfterEveryValue() {
    val shipped = ShippedShellState()
    var state: dev.deepu.fast.core.domain.ShellState? = null
    val codec = ShellStreamCodec()
    val script =
      listOf(
        "snapshot", "synchronized", "project-updated", "thread-updated", "thread-patched", "cursor", "thread-archived-move",
        "two-projects-same-titles", "thread-removed", "project-removed", "synchronized-through",
      )
    for (name in script) {
      for (value in Golden.values("shell/$name")) {
        val outcome = ShippedShellReducer.apply(shipped, value)
        when (val result = ShellReducer.reduce(state, codec.decode(value.toString()))) {
          is ShellReduction.Applied -> state = result.state
          ShellReduction.Unchanged -> Unit
          ShellReduction.SnapshotRequired -> assertEquals(ShellOutcome.SnapshotRequired, outcome, name)
        }
        val held = state!!
        assertEquals(shipped.threads.keys, held.threads.toMap().keys, "$name threads")
        assertEquals(shipped.projects.keys, held.projects.toMap().keys, "$name projects")
        assertEquals(shipped.threads.mapValues { it.value.string("title") }, held.threads.toMap().mapValues { it.value.title }, "$name titles")
        assertEquals(shipped.threads.mapValues { it.value.string("status") }, held.threads.toMap().mapValues { wire(it.value.status) }, "$name statuses")
      }
    }
  }
}
