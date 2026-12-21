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
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertIs
import kotlinx.serialization.json.JsonObject

private object CodecLiveFixture {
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

private class CodecThreadStepper(private val threadId: ThreadId) {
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

class CodecPerfTest {
  private val thread = ThreadId(HeavyThread.THREAD)
  private val slicer = FrameSlicer()

  @Volatile private var blackhole: Any? = null

  private val retain: (ThreadStreamValue) -> Unit = { blackhole = it }

  private fun frameOf(snapshot: JsonObject): String = """{"_tag":"Chunk","requestId":"7","values":[$snapshot]}"""

  private fun sliceAndDecode(codec: ThreadStreamCodec, frame: String) {
    slicer.slice(
      frame,
      object : FrameSink {
        override fun chunk(requestId: String, text: String, start: Int, end: Int) = codec.decodeValues(text, start, end, retain)

        override fun exit(requestId: String, text: String, start: Int, end: Int) = Unit

        override fun defect(text: String, start: Int, end: Int) = Unit

        override fun ping() = Unit

        override fun pong() = Unit

        override fun eof() = Unit

        override fun unknown() = Unit
      },
    )
  }

  private fun routeOnly(frame: String) {
    slicer.slice(
      frame,
      object : FrameSink {
        override fun chunk(requestId: String, text: String, start: Int, end: Int) {
          blackhole = end - start
        }

        override fun exit(requestId: String, text: String, start: Int, end: Int) = Unit

        override fun defect(text: String, start: Int, end: Int) = Unit

        override fun ping() = Unit

        override fun pong() = Unit

        override fun eof() = Unit

        override fun unknown() = Unit
      },
    )
  }

  private data class Timing(val min: Double, val p50: Double, val p99: Double)

  private fun measureMicros(work: () -> Unit): Timing {
    val times = DoubleArray(SAMPLES)
    for (i in 0 until SAMPLES) {
      val start = System.nanoTime()
      work()
      times[i] = (System.nanoTime() - start) / 1_000.0
    }
    return timing(times)
  }

  private fun timing(times: DoubleArray): Timing {
    times.sort()
    return Timing(times[0], times[times.size / 2], times[(times.size - 1) * 99 / 100])
  }

  private fun report(timings: List<Pair<String, Timing>>) {
    for ((name, t) in timings) println("codec-bench %-40s min %6.1f  p50 %6.1f  p99 %7.1f µs".format(name, t.min, t.p50, t.p99))
  }

  @Test
  fun measureHeavySnapshotDecode() {
    val plain = HeavyThread.plain()
    val plainFrame = frameOf(plain)
    val compactFrame = frameOf(HeavyThread.compact(plain))
    val reusedPlain = ThreadStreamCodec(thread)
    val reusedCompact = ThreadStreamCodec(thread)
    val paths =
      listOf<Pair<String, () -> Unit>>(
        "streaming codec, plain (fresh)" to { sliceAndDecode(ThreadStreamCodec(thread), plainFrame) },
        "streaming codec, plain (reused)" to { sliceAndDecode(reusedPlain, plainFrame) },
        "streaming codec, compact (fresh)" to { sliceAndDecode(ThreadStreamCodec(thread), compactFrame) },
        "streaming codec, compact (reused)" to { sliceAndDecode(reusedCompact, compactFrame) },
        "frame routing only, plain" to { routeOnly(plainFrame) },
        "frame routing only, compact" to { routeOnly(compactFrame) },
      )
    for ((_, work) in paths) repeat(WARM_UPS) { work() }
    println("codec-bench heavy snapshot, plain ${plainFrame.length} chars, compact ${compactFrame.length} chars, every path warmed $WARM_UPS times first, $SAMPLES samples")
    report(paths.map { (name, work) -> name to measureMicros(work) })
  }

  @Test
  fun measureLiveTokenOnThreeThousandRows() {
    val base = CodecLiveFixture.state()
    val runId = base.runs.toMap().values.last().id
    val asciiChunk = "token word "
    val streams =
      listOf(
        "live 3000-row tail text-delta" to
          List(LIVE_FRAMES) { i -> CodecLiveFixture.deltaFrame(10_001L + i, CodecLiveFixture.TAIL_MESSAGE, CodecLiveFixture.TAIL_ITEM, i * asciiChunk.length, asciiChunk) },
        "live 3000-row head text-delta" to
          List(LIVE_FRAMES) { i -> CodecLiveFixture.deltaFrame(10_001L + i, CodecLiveFixture.HEAD_MESSAGE, CodecLiveFixture.HEAD_ITEM, i * asciiChunk.length, asciiChunk) },
        "live 3000-row new item append" to List(LIVE_FRAMES) { i -> CodecLiveFixture.newItemFrame(10_001L + i, CodecLiveFixture.ROW_COUNT + 1L + i, runId) },
        "live 3000-row run updated" to List(LIVE_FRAMES) { i -> CodecLiveFixture.runUpdatedFrame(10_001L + i, runId, if (i % 2 == 0) "running" else "completed") },
      )
    val steppers = streams.map { CodecThreadStepper(CodecLiveFixture.threadId).also { it.state = base } }
    for ((index, stream) in streams.withIndex()) for (i in 0 until LIVE_WARM_UPS) blackhole = steppers[index].step(stream.second[i])
    steppers[streams.indexOfFirst { it.first == "live 3000-row new item append" }].state = base
    val timings =
      streams.mapIndexed { index, (name, frames) ->
        val times = DoubleArray(LIVE_FRAMES - LIVE_WARM_UPS)
        for (i in times.indices) {
          val frame = frames[LIVE_WARM_UPS + i]
          val start = System.nanoTime()
          blackhole = steppers[index].step(frame)
          times[i] = (System.nanoTime() - start) / 1_000.0
        }
        name to timing(times)
      }
    report(timings)
  }

  private companion object {
    const val WARM_UPS = 1_000
    const val SAMPLES = 201
    const val LIVE_FRAMES = 3_500
    const val LIVE_WARM_UPS = 3_000
  }
}
