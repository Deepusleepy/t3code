package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.testing.HeavyThread
import java.lang.management.ManagementFactory
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import dev.deepu.fast.core.sync.ThreadReducer as ShippedThreadReducer

/**
 * The decode budget: turning a heavy snapshot frame into the typed model may allocate at most four
 * bytes per byte of uncompressed JSON, counting frame routing, a fresh codec and everything the
 * model retains.
 */
class DecodeBudgetTest {
  private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
  private val thread = ThreadId(HeavyThread.THREAD)
  private val slicer = FrameSlicer()

  @Volatile private var blackhole: Any? = null

  private val retain: (ThreadStreamValue) -> Unit = { blackhole = it }

  private fun allocatedBy(work: () -> Unit): Long {
    check(threads.isThreadAllocatedMemorySupported) { "this JVM cannot count allocated bytes, so the budget cannot be measured" }
    threads.isThreadAllocatedMemoryEnabled = true
    val self = Thread.currentThread().id
    val before = threads.getThreadAllocatedBytes(self)
    work()
    val after = threads.getThreadAllocatedBytes(self)
    check(before >= 0 && after >= before) { "allocation counter read $before then $after" }
    return after - before
  }

  private fun worstAllocation(work: () -> Unit): Long {
    repeat(WARM_UPS) { work() }
    return (1..SAMPLES).maxOf { allocatedBy(work) }
  }

  private fun frameOf(snapshot: JsonObject): String = """{"_tag":"Chunk","requestId":"7","values":[$snapshot]}"""

  private fun decode(frame: String) {
    val codec = ThreadStreamCodec(thread)
    slicer.slice(
      frame,
      object : FrameSink {
        override fun chunk(requestId: String, text: String, start: Int, end: Int) {
          codec.decodeValues(text, start, end, retain)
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

  private fun shippedDecode(frame: String) {
    for (parsed in RpcFrames.parse(frame)) {
      if (parsed is ServerFrame.Chunk) parsed.values.forEach { blackhole = ShippedThreadReducer.snapshot(it as JsonObject) }
    }
  }

  @Test
  fun heavySnapshotDecodesWithinFourBytesPerJsonByte() {
    val plain = HeavyThread.plain()
    val forms = mapOf("plain" to frameOf(plain), "compact" to frameOf(HeavyThread.compact(plain)))
    for ((form, frame) in forms) {
      val jsonBytes = frame.encodeToByteArray().size
      val bytes = worstAllocation { decode(frame) }
      val ratio = bytes.toDouble() / jsonBytes
      println("decode budget $form: $jsonBytes JSON bytes, $bytes B allocated, ${"%.2f".format(ratio)} allocated bytes per JSON byte")
      assertTrue(ratio <= BUDGET, "$form decode allocated $ratio bytes per JSON byte, budget is $BUDGET")
    }
  }

  @Test
  fun heavySnapshotDecodesLeanerThanTheShippedRuntime() {
    val frame = frameOf(HeavyThread.plain())
    val jsonBytes = frame.encodeToByteArray().size
    val shipped = worstAllocation { shippedDecode(frame) }
    val streaming = worstAllocation { decode(frame) }
    assertTrue(blackhole is ThreadStreamValue.Snapshot)
    println("decode budget shipped runtime, plain: $shipped B (${"%.2f".format(shipped.toDouble() / jsonBytes)} B/B), ${"%.1f".format(shipped.toDouble() / streaming)}x the streaming codec")
    assertTrue(streaming * 2 <= shipped, "streaming decode allocated $streaming bytes, shipped runtime $shipped")
  }

  private companion object {
    const val BUDGET = 4.0
    const val WARM_UPS = 400
    const val SAMPLES = 10
  }
}
