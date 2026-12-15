package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.feed.TurnItemDecoder
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.sync.ThreadProjection
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.chunkValues
import dev.deepu.fast.core.testing.eachChunk
import kotlin.test.Test
import kotlinx.serialization.json.JsonObject
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

class CodecPerfTest {
  private val thread = ThreadId(HeavyThread.THREAD)

  private fun frameOf(snapshot: JsonObject): String = """{"_tag":"Chunk","requestId":"7","values":[$snapshot]}"""

  private fun shippedSnapshots(frame: String): List<ThreadProjection> =
    RpcFrames.parse(frame).filterIsInstance<ServerFrame.Chunk>().flatMap { chunk -> chunk.values.map { ShippedThreadReducer.snapshot(it as JsonObject) } }

  private fun medianMicros(work: () -> Unit): Double {
    repeat(WARM_UPS) { work() }
    return List(SAMPLES) {
      val start = System.nanoTime()
      work()
      (System.nanoTime() - start) / 1_000.0
    }.sorted()[SAMPLES / 2]
  }

  @Test
  fun measureHeavySnapshotDecode() {
    val plain = HeavyThread.plain()
    val plainFrame = frameOf(plain)
    val compactFrame = frameOf(HeavyThread.compact(plain))
    var sink = 0
    val streamingPlain = medianMicros { sink += ThreadStreamCodec(thread).chunkValues(plainFrame).size }
    val streamingCompact = medianMicros { sink += ThreadStreamCodec(thread).chunkValues(compactFrame).size }
    val routing = medianMicros { eachChunk(plainFrame) { _, start, end -> sink += end - start } }
    val shippedTree = medianMicros { shippedSnapshots(plainFrame) }
    val shippedTyped = medianMicros { shippedSnapshots(plainFrame).forEach { projection -> projection.visible.forEach { sink += TurnItemDecoder.decode(it.item).hashCode() } } }
    check(sink != 0)
    println("codec-bench heavy snapshot, plain ${plainFrame.length} chars, compact ${compactFrame.length} chars, median of $SAMPLES")
    println("codec-bench streaming codec, plain, typed model                %8.1f µs".format(streamingPlain))
    println("codec-bench streaming codec, compact, typed model              %8.1f µs".format(streamingCompact))
    println("codec-bench frame routing only, plain                             %8.1f µs".format(routing))
    println("codec-bench shipped runtime, plain, JSON tree only        %8.1f µs".format(shippedTree))
    println("codec-bench shipped runtime, plain, tree and typed items  %8.1f µs".format(shippedTyped))
  }

  private companion object {
    const val WARM_UPS = 300
    const val SAMPLES = 101
  }
}
