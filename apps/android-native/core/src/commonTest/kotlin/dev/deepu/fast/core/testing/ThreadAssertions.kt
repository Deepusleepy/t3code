package dev.deepu.fast.core.testing

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.wire.ThreadStreamCodec
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

val T1 = ThreadId("t1")

fun decodeThread(wire: String, thread: ThreadId = T1): ThreadStreamValue = ThreadStreamCodec(thread).decode(wire)

fun decodeSnapshot(wire: String, thread: ThreadId = T1): ThreadState = assertIs<ThreadStreamValue.Snapshot>(decodeThread(wire, thread)).state

fun decodePage(wire: String, thread: ThreadId = T1): HistoryPage = ThreadStreamCodec(thread).decodeHistoryPage(wire)

/** Applies [value] the way the engine will: an unchanged result keeps the state, a rejection fails the test. */
fun ThreadState?.reduced(value: ThreadStreamValue, thread: ThreadId = T1): ThreadState =
  when (val result = ThreadReducer.reduce(this, value, thread)) {
    is ThreadReduction.Applied -> result.state
    ThreadReduction.Unchanged -> this ?: fail("nothing held and nothing applied")
    is ThreadReduction.Rejected -> fail("rejected $value: ${result.reason}")
  }

/** Compares what a thread means, ignoring how its rows are split into pages. */
fun assertSameThread(expected: ThreadState, actual: ThreadState, context: String = "") {
  assertEquals(expected.meta, actual.meta, "$context thread")
  assertEquals(expected.activityAt, actual.activityAt, "$context activity time")
  assertEquals(expected.cursor, actual.cursor, "$context sequence")
  assertSameRecords(expected.runs, actual.runs, "$context runs")
  assertSameRecords(expected.messages, actual.messages, "$context messages")
  assertSameRecords(expected.requests, actual.requests, "$context requests")
  assertSameRecords(expected.items, actual.items, "$context items")
  assertSameRecords(expected.deps.attempts, actual.deps.attempts, "$context attempts")
  assertSameRecords(expected.deps.subagents, actual.deps.subagents, "$context subagents")
  assertSameRecords(expected.deps.plans, actual.deps.plans, "$context plans")
  assertSameRecords(expected.deps.checkpoints, actual.deps.checkpoints, "$context checkpoints")
  assertSameRecords(expected.deps.inherited, actual.deps.inherited, "$context inherited items")
  assertEquals(expected.timeline.refs().map(::describe), actual.timeline.refs().map(::describe), "$context rows")
  assertEquals(expected.timeline.olderCursor, actual.timeline.olderCursor, "$context older cursor")
  if (expected.timeline.isPartial) assertEquals(expected.watermark, actual.watermark, "$context watermark")
}

private fun describe(ref: ItemRef): String = "${ref.item.value}@${ref.source.value} ${ref.visibility} ${ref.ordinal}"

private fun <V : Any> assertSameRecords(expected: RecordMap<V>, actual: RecordMap<V>, context: String) {
  val want = expected.toMap()
  val have = actual.toMap()
  assertEquals(want.keys, have.keys, "$context ids")
  for ((id, value) in want) assertEquals(value, have[id], "$context $id")
}
