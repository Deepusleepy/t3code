package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.feed.TurnItemDecoder
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.testing.HeavyThread
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

class CodecPerfTest {
  private val thread = ThreadId(HeavyThread.THREAD)
  private val slicer = FrameSlicer()

  @Volatile private var blackhole: Any? = null

  private val retain: (ThreadStreamValue) -> Unit = { blackhole = it }

  private fun frameOf(snapshot: JsonObject): String = """{"_tag":"Chunk","requestId":"7","values":[$snapshot]}"""

  private fun shippedSnapshots(frame: String): List<ThreadProjection> =
    RpcFrames.parse(frame).filterIsInstance<ServerFrame.Chunk>().flatMap { chunk -> chunk.values.map { ShippedThreadReducer.snapshot(it as JsonObject) } }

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
        "shipped runtime, plain, tree only" to { blackhole = shippedSnapshots(plainFrame) },
        "shipped runtime, plain, typed" to {
          var last: Any? = null
          for (projection in shippedSnapshots(plainFrame)) {
            for (row in projection.visible) last = TurnItemDecoder.decode(row.item)
          }
          blackhole = last
        },
      )
    for ((_, work) in paths) repeat(WARM_UPS) { work() }
    println("codec-bench heavy snapshot, plain ${plainFrame.length} chars, compact ${compactFrame.length} chars, every path warmed $WARM_UPS times first, $SAMPLES samples")
    report(paths.map { (name, work) -> name to measureMicros(work) })
  }

  @Test
  fun measureLiveTokenOnThreeThousandRows() {
    val base = LiveThreadFixture.state()
    val runId = base.runs.toMap().values.last().id
    val asciiChunk = "token word "
    val streams =
      listOf(
        "live 3000-row tail text-delta" to
          List(LIVE_FRAMES) { i -> LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.TAIL_MESSAGE, LiveThreadFixture.TAIL_ITEM, i * asciiChunk.length, asciiChunk) },
        "live 3000-row head text-delta" to
          List(LIVE_FRAMES) { i -> LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.HEAD_MESSAGE, LiveThreadFixture.HEAD_ITEM, i * asciiChunk.length, asciiChunk) },
        "live 3000-row new item append" to List(LIVE_FRAMES) { i -> LiveThreadFixture.newItemFrame(10_001L + i, LiveThreadFixture.ROW_COUNT + 1L + i, runId) },
        "live 3000-row run updated" to List(LIVE_FRAMES) { i -> LiveThreadFixture.runUpdatedFrame(10_001L + i, runId, if (i % 2 == 0) "running" else "completed") },
      )
    val steppers = streams.map { ThreadStepper(LiveThreadFixture.threadId).also { it.state = base } }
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
    for ((name, t) in timings.take(2)) assertTrue(t.p50 <= 100.0 && t.p99 <= 150.0, "$name timing p50=${t.p50} p99=${t.p99} exceeded 100/150 µs")
  }

  private companion object {
    const val WARM_UPS = 1_000
    const val SAMPLES = 201
    const val LIVE_FRAMES = 3_500
    const val LIVE_WARM_UPS = 3_000
  }
}
