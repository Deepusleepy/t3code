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

  private fun measureMicros(warmups: Int = WARM_UPS, samples: Int = SAMPLES, work: () -> Unit): Timing {
    repeat(warmups) { work() }
    val times = DoubleArray(samples)
    for (i in 0 until samples) {
      val start = System.nanoTime()
      work()
      times[i] = (System.nanoTime() - start) / 1_000.0
    }
    times.sort()
    return Timing(times[0], times[samples / 2], times[(samples - 1) * 99 / 100])
  }

  @Test
  fun measureHeavySnapshotDecode() {
    val plain = HeavyThread.plain()
    val plainFrame = frameOf(plain)
    val compactFrame = frameOf(HeavyThread.compact(plain))
    val reusedPlain = ThreadStreamCodec(thread)
    val reusedCompact = ThreadStreamCodec(thread)

    val streamingPlain = measureMicros { sliceAndDecode(ThreadStreamCodec(thread), plainFrame) }
    val streamingPlainReused = measureMicros { sliceAndDecode(reusedPlain, plainFrame) }
    val streamingCompact = measureMicros { sliceAndDecode(ThreadStreamCodec(thread), compactFrame) }
    val streamingCompactReused = measureMicros { sliceAndDecode(reusedCompact, compactFrame) }
    val routingPlain = measureMicros { routeOnly(plainFrame) }
    val routingCompact = measureMicros { routeOnly(compactFrame) }
    val shippedTree = measureMicros { blackhole = shippedSnapshots(plainFrame) }
    val shippedTyped =
      measureMicros {
        var last: Any? = null
        for (projection in shippedSnapshots(plainFrame)) {
          for (row in projection.visible) last = TurnItemDecoder.decode(row.item)
        }
        blackhole = last
      }

    println("codec-bench heavy snapshot, plain ${plainFrame.length} chars, compact ${compactFrame.length} chars, $WARM_UPS warmups, $SAMPLES samples")
    println("codec-bench streaming codec, plain (fresh)     min %6.1f  p50 %6.1f  p99 %7.1f µs".format(streamingPlain.min, streamingPlain.p50, streamingPlain.p99))
    println("codec-bench streaming codec, plain (reused)    min %6.1f  p50 %6.1f  p99 %7.1f µs".format(streamingPlainReused.min, streamingPlainReused.p50, streamingPlainReused.p99))
    println("codec-bench streaming codec, compact (fresh)   min %6.1f  p50 %6.1f  p99 %7.1f µs".format(streamingCompact.min, streamingCompact.p50, streamingCompact.p99))
    println("codec-bench streaming codec, compact (reused)  min %6.1f  p50 %6.1f  p99 %7.1f µs".format(streamingCompactReused.min, streamingCompactReused.p50, streamingCompactReused.p99))
    println("codec-bench frame routing only, plain          min %6.1f  p50 %6.1f  p99 %7.1f µs".format(routingPlain.min, routingPlain.p50, routingPlain.p99))
    println("codec-bench frame routing only, compact        min %6.1f  p50 %6.1f  p99 %7.1f µs".format(routingCompact.min, routingCompact.p50, routingCompact.p99))
    println("codec-bench shipped runtime, plain, tree only  min %6.1f  p50 %6.1f  p99 %7.1f µs".format(shippedTree.min, shippedTree.p50, shippedTree.p99))
    println("codec-bench shipped runtime, plain, typed      min %6.1f  p50 %6.1f  p99 %7.1f µs".format(shippedTyped.min, shippedTyped.p50, shippedTyped.p99))
  }

  @Test
  fun measureLiveTokenOnThreeThousandRows() {
    val base = LiveThreadFixture.state()
    val runId = base.runs.toMap().values.last().id
    val asciiChunk = "token word "
    val tailFrames =
      List(3_500) { i ->
        LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.TAIL_MESSAGE, LiveThreadFixture.TAIL_ITEM, i * asciiChunk.length, asciiChunk)
      }
    val headFrames =
      List(3_500) { i ->
        LiveThreadFixture.deltaFrame(10_001L + i, LiveThreadFixture.HEAD_MESSAGE, LiveThreadFixture.HEAD_ITEM, i * asciiChunk.length, asciiChunk)
      }
    val newItemFrames = List(3_500) { i -> LiveThreadFixture.newItemFrame(10_001L + i, LiveThreadFixture.ROW_COUNT + 1L + i, runId) }
    val runFrames = List(3_500) { i -> LiveThreadFixture.runUpdatedFrame(10_001L + i, runId, if (i % 2 == 0) "running" else "completed") }

    fun measureStream(frames: List<String>, warmupCount: Int = 3_000): Timing {
      val stepper = ThreadStepper(LiveThreadFixture.threadId).also { it.state = base }
      for (i in 0 until warmupCount) blackhole = stepper.step(frames[i])
      val count = frames.size - warmupCount
      val times = DoubleArray(count)
      for (i in 0 until count) {
        val frame = frames[warmupCount + i]
        val start = System.nanoTime()
        blackhole = stepper.step(frame)
        times[i] = (System.nanoTime() - start) / 1_000.0
      }
      times.sort()
      return Timing(times[0], times[count / 2], times[(count - 1) * 99 / 100])
    }

    val tail = measureStream(tailFrames)
    val head = measureStream(headFrames)
    val newRow = measureStream(newItemFrames)
    val runUpd = measureStream(runFrames)

    println("codec-bench live 3000-row tail text-delta      min %6.1f  p50 %6.1f  p99 %7.1f µs".format(tail.min, tail.p50, tail.p99))
    println("codec-bench live 3000-row head text-delta      min %6.1f  p50 %6.1f  p99 %7.1f µs".format(head.min, head.p50, head.p99))
    println("codec-bench live 3000-row new item append      min %6.1f  p50 %6.1f  p99 %7.1f µs".format(newRow.min, newRow.p50, newRow.p99))
    println("codec-bench live 3000-row run updated          min %6.1f  p50 %6.1f  p99 %7.1f µs".format(runUpd.min, runUpd.p50, runUpd.p99))

    assertTrue(tail.p50 <= 100.0 && tail.p99 <= 150.0, "tail token timing p50=${tail.p50} p99=${tail.p99} exceeded 100/150 µs")
    assertTrue(head.p50 <= 100.0 && head.p99 <= 150.0, "head token timing p50=${head.p50} p99=${head.p99} exceeded 100/150 µs")
  }

  private companion object {
    const val WARM_UPS = 1_000
    const val SAMPLES = 201
  }
}
