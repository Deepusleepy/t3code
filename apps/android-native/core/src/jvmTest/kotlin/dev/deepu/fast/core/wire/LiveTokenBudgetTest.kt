package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.decodeSnapshot
import java.lang.management.ManagementFactory
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal object LiveThreadFixture {
  val threadId = ThreadId(HeavyThread.THREAD)
  const val ROW_COUNT = 3_000
  const val STREAM_PAIRS = 40
  const val HEAD_MESSAGE = "m-stream-0"
  const val HEAD_ITEM = "i-stream-0"
  const val TAIL_MESSAGE = "m-stream-39"
  const val TAIL_ITEM = "i-stream-39"

  fun state(): ThreadState {
    val seed = decodeSnapshot(HeavyThread.plain().toString(), threadId)
    val runId = seed.runs.toMap().values.last().id
    val runs = LinkedHashMap(seed.runs.toMap())
    val lastRun = runs.getValue(runId.value).copy(status = RunStatus.Running)
    runs[runId.value] = lastRun
    val items = LinkedHashMap<String, TurnItem>(ROW_COUNT * 4 / 3 + 16)
    val messages = LinkedHashMap<String, Message>(STREAM_PAIRS * 2 + 16)
    val refs = ArrayList<ItemRef>(ROW_COUNT)
    val ts = Timestamp(1_797_321_600_000L)
    val template = seed.items.toMap().values.first { it is TurnItem.CommandExecution } as TurnItem.CommandExecution

    fun addStreaming(slot: Int, ordinal: Long) {
      val msgId = MessageId("m-stream-$slot")
      val itemId = ItemId("i-stream-$slot")
      val header = ItemHeader(itemId, runId, "n-$ordinal", null, null, ordinal, ItemStatus.Running, null, ts, ts, Timestamp.None, false, null)
      val text = TextChunks.Empty
      messages[msgId.value] = Message(msgId, runId, MessageRole.Assistant, text, complete = false, emptyList(), ts, ts)
      items[itemId.value] = TurnItem.AssistantMessage(header, msgId, text, streaming = true, phase = null, asyncDelivery = false, attachmentCount = 0)
      refs.add(ItemRef(threadId, itemId, Visibility.Local, ordinal))
    }

    addStreaming(0, 1L)
    for (ordinal in 2..(ROW_COUNT - STREAM_PAIRS + 1)) {
      val itemId = ItemId("i-row-$ordinal")
      val header = template.header.copy(id = itemId, runId = runId, ordinal = ordinal.toLong())
      items[itemId.value] = template.copy(header = header)
      refs.add(ItemRef(threadId, itemId, Visibility.Local, ordinal.toLong()))
    }
    for (slot in 1 until STREAM_PAIRS) {
      addStreaming(slot, (ROW_COUNT - STREAM_PAIRS + 1 + slot).toLong())
    }
    check(refs.size == ROW_COUNT)
    return seed.copy(
      runs = RecordMap.owning(runs),
      messages = RecordMap.owning(messages),
      items = RecordMap.owning(items),
      timeline = Timeline(null, seed.timeline.olderLoad, listOf(Page(null, refs)), null),
      watermark = ROW_COUNT.toLong(),
      cursor = Seq(10_000L),
    )
  }

  fun deltaFrame(seq: Long, msgId: String, itemId: String, offset: Int, chunk: String): String =
    """{"_tag":"Chunk","requestId":"7","values":[{"kind":"text-delta","sequence":$seq,"target":"message","id":"$msgId","mirrorItemId":"$itemId","offset":$offset,"chunk":"$chunk","occurredAt":"2026-12-15T08:00:00.000Z"}]}"""

  fun newItemFrame(seq: Long, ordinal: Long, runId: RunId): String {
    val raw = Golden.values("events/B-command_execution").single().toString()
    val payload =
      raw
        .replace(""""sequence":59""", """"sequence":$seq""")
        .replace(""""threadId":"t1"""", """"threadId":"${threadId.value}"""")
        .replace(""""id":"i1"""", """"id":"i-new-$ordinal"""")
        .replace(""""runId":"r1"""", """"runId":"${runId.value}"""")
        .replace(""""ordinal":1""", """"ordinal":$ordinal""")
    return """{"_tag":"Chunk","requestId":"7","values":[$payload]}"""
  }

  fun runUpdatedFrame(seq: Long, runId: RunId, status: String): String {
    val raw = Golden.values("events/A-run.updated").single().toString()
    val payload =
      raw
        .replace(""""sequence":29""", """"sequence":$seq""")
        .replace(""""threadId":"t1"""", """"threadId":"${threadId.value}"""")
        .replace(""""id":"r1"""", """"id":"${runId.value}"""")
        .replace(""""status":"completed"""", """"status":"$status"""")
    return """{"_tag":"Chunk","requestId":"7","values":[$payload]}"""
  }
}

internal class ThreadStepper(private val threadId: ThreadId) {
  private val slicer = FrameSlicer()
  private val codec = ThreadStreamCodec(threadId)
  var state: ThreadState? = null
  private val apply: (ThreadStreamValue) -> Unit = { value ->
    val result = assertIs<ThreadReduction.Applied>(ThreadReducer.reduce(state, value, threadId))
    state = result.state
  }
  private val sink =
    object : FrameSink {
      override fun chunk(requestId: String, text: String, start: Int, end: Int) = codec.decodeValues(text, start, end, apply)

      override fun exit(requestId: String, text: String, start: Int, end: Int) = Unit

      override fun defect(text: String, start: Int, end: Int) = Unit

      override fun ping() = Unit

      override fun pong() = Unit

      override fun eof() = Unit

      override fun unknown() = Unit
    }

  fun step(frame: String): ThreadState {
    slicer.slice(frame, sink)
    return state!!
  }
}

/**
 * The live-token allocation gate on a 3,000-row thread: full frame slicing, stream decode and pure
 * reduction must stay at or below 4 KB per token (p99 and across multi-id map updates) and per new
 * appended row.
 */
class LiveTokenBudgetTest {
  private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  @Volatile private var blackhole: Any? = null

  private fun allocatedBy(work: () -> Any?): Long {
    check(threads.isThreadAllocatedMemorySupported) { "this JVM cannot count allocated bytes, so the budget cannot be measured" }
    threads.isThreadAllocatedMemoryEnabled = true
    val self = Thread.currentThread().id
    val before = threads.getThreadAllocatedBytes(self)
    blackhole = work()
    val after = threads.getThreadAllocatedBytes(self)
    check(before >= 0 && after >= before) { "allocation counter read $before then $after" }
    return after - before
  }

  private fun percentile(sorted: LongArray, p: Int): Long = sorted[((sorted.size - 1) * p) / 100]

  private fun measureTokens(frames: List<String>, warmupCount: Int = 100): LongArray {
    val base = LiveThreadFixture.state()
    val warmup = ThreadStepper(LiveThreadFixture.threadId).also { it.state = base }
    for (index in 0 until warmupCount) blackhole = warmup.step(frames[index])

    val stepper = ThreadStepper(LiveThreadFixture.threadId).also { it.state = base }
    val samples = LongArray(frames.size)
    for (index in frames.indices) {
      val frame = frames[index]
      samples[index] = allocatedBy { stepper.step(frame) }
    }
    samples.sort()
    return samples
  }

  @Test
  fun liveTokensOnThreeThousandRowsStayWithinFourKilobytes() {
    val asciiChunk = "token word "
    val utf16Chunk = "token \u2014 \u4E16\u754C "
    val asciiFrames =
      List(300) { i ->
        LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.TAIL_MESSAGE, LiveThreadFixture.TAIL_ITEM, i * asciiChunk.length, asciiChunk)
      }
    val utf16Frames =
      List(300) { i ->
        LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.TAIL_MESSAGE, LiveThreadFixture.TAIL_ITEM, i * utf16Chunk.length, utf16Chunk)
      }
    val headFrames =
      List(300) { i ->
        LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.HEAD_MESSAGE, LiveThreadFixture.HEAD_ITEM, i * asciiChunk.length, asciiChunk)
      }
    val offsets = IntArray(LiveThreadFixture.STREAM_PAIRS)
    val multiIdFrames =
      List(200) { i ->
        val slot = i % LiveThreadFixture.STREAM_PAIRS
        val offset = offsets[slot]
        offsets[slot] = offset + utf16Chunk.length
        LiveThreadFixture.deltaFrame(10_001L + i, "m-stream-$slot", "i-stream-$slot", offset, utf16Chunk)
      }

    for ((name, frames) in listOf("tail-ascii" to asciiFrames, "tail-utf16" to utf16Frames, "head-ascii" to headFrames, "multi-id-40-utf16" to multiIdFrames)) {
      val sorted = measureTokens(frames)
      val p50 = percentile(sorted, 50)
      val p99 = percentile(sorted, 99)
      val max = sorted.last()
      println("live-token budget $name (3000 rows): p50=${p50}B p99=${p99}B max=${max}B")
      assertTrue(p99 <= TOKEN_BUDGET_BYTES, "$name p99 allocated $p99 B, budget is $TOKEN_BUDGET_BYTES B")
      assertTrue(max <= TOKEN_BUDGET_BYTES, "$name max spike allocated $max B, budget is $TOKEN_BUDGET_BYTES B")
    }
  }

  @Test
  fun newRowAppendOnThreeThousandRowsAvoidsFullListCopy() {
    val base = LiveThreadFixture.state()
    val runId = base.runs.toMap().values.last().id
    val frames = List(100) { i -> LiveThreadFixture.newItemFrame(10_001L + i, LiveThreadFixture.ROW_COUNT + 1L + i, runId) }

    val warmup = ThreadStepper(LiveThreadFixture.threadId).also { it.state = base }
    for (frame in frames) blackhole = warmup.step(frame)

    val stepper = ThreadStepper(LiveThreadFixture.threadId).also { it.state = base }
    val samples = LongArray(frames.size)
    for (i in frames.indices) {
      val frame = frames[i]
      samples[i] = allocatedBy { stepper.step(frame) }
    }
    samples.sort()
    val p50 = percentile(samples, 50)
    val p99 = percentile(samples, 99)
    val max = samples.last()
    println("live-token budget new-row-append (3000 rows): p50=${p50}B p99=${p99}B max=${max}B")
    assertTrue(p99 <= TOKEN_BUDGET_BYTES, "new-row append p99 allocated $p99 B, budget is $TOKEN_BUDGET_BYTES B")
    assertTrue(max <= TOKEN_BUDGET_BYTES, "new-row append max allocated $max B, budget is $TOKEN_BUDGET_BYTES B")
  }

  private companion object {
    const val TOKEN_BUDGET_BYTES = 4_096L
  }
}
