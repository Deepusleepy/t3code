package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.wire.WireFault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class DecodeLaneTest {
  private class Out : LaneOutput<String> {
    val log = ArrayList<String>()

    override fun decoded(values: List<String>, chars: Int) {
      log += "decoded ${values.single()}"
    }

    override fun undecodable(detail: String, form: OptIn?) {
      log += "undecodable $detail $form"
    }

    override fun overflow(pendingChars: Long) {
      log += "overflow $pendingChars"
    }

    override fun ended(end: StreamEnd) {
      log += "ended $end"
    }
  }

  private class Handle : StreamHandle {
    override val heardAtMs = 0L
    var acks = 0

    override fun ack() {
      acks++
    }

    override fun caughtUp() = Unit

    override fun cancel() = Unit
  }

  private val decoder = ChunkDecoder<String> { text, start, end, out ->
    val value = text.substring(start, end)
    if (value.startsWith("bad")) throw WireFault("cannot read $value", OptIn.TextDeltas)
    out += value
  }

  private fun TestScope.lane(out: Out, soft: Long = 1_000, hard: Long = 10_000, inline: Int = 4): DecodeLane<String> =
    DecodeLane(decoder, CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler)), out, soft, hard, inline)

  private fun DecodeLane<String>.send(value: String) = chunk("<$value>", 1, value.length + 1)

  @Test
  fun aSmallChunkWithNothingAheadOfItIsDecodedWhereItArrives() = runTest {
    val out = Out()
    val laneJob = SupervisorJob(backgroundScope.coroutineContext[Job])
    val lane = DecodeLane(decoder, CoroutineScope(backgroundScope.coroutineContext + laneJob + StandardTestDispatcher(testScheduler)), out, 1_000, 10_000, 4)
    lane.bind(Handle())
    lane.send("a")
    assertEquals(listOf("decoded a"), out.log)
    assertEquals(0, laneJob.children.count())
    lane.close()
  }

  @Test
  fun aLargeChunkIsDecodedOffTheRouterAndEverythingBehindItKeepsWireOrder() = runTest {
    val out = Out()
    val lane = lane(out)
    lane.bind(Handle())
    lane.send("large-1")
    lane.send("b")
    lane.send("large-2")
    lane.ended(StreamEnd.Completed)
    assertTrue(out.log.isEmpty())
    runCurrent()
    assertEquals(listOf("decoded large-1", "decoded b", "decoded large-2", "ended Completed"), out.log)
    lane.send("c")
    assertEquals(4, out.log.size)
  }

  @Test
  fun theHostGetsCreditForTheNextChunkOnlyWhileTheOwnerKeepsUp() = runTest {
    val out = Out()
    val lane = lane(out, soft = 10)
    val handle = Handle()
    lane.bind(handle)
    lane.send("12345678")
    assertEquals(1, handle.acks)
    lane.send("abcdefgh")
    lane.send("ABCDEFGH")
    assertEquals(1, handle.acks)
    lane.applied(8)
    assertEquals(1, handle.acks)
    lane.applied(8)
    assertEquals(3, handle.acks)
    runCurrent()
    assertEquals(3, out.log.size)
  }

  @Test
  fun creditForChunksThatArriveBeforeTheSubscribeReturnsGoesOutWhenItDoes() = runTest {
    val out = Out()
    val lane = lane(out)
    val handle = Handle()
    lane.send("a")
    lane.send("b")
    assertEquals(listOf("decoded a", "decoded b"), out.log)
    lane.bind(handle)
    assertEquals(2, handle.acks)
  }

  @Test
  fun workThatOutgrowsTheHardBudgetIsReportedOnceAndNothingMoreIsDecoded() = runTest {
    val out = Out()
    val lane = lane(out, soft = 4, hard = 12)
    val handle = Handle()
    lane.bind(handle)
    lane.send("12345678")
    lane.send("abcdefgh")
    lane.send("z")
    lane.ended(StreamEnd.Completed)
    runCurrent()
    assertEquals(listOf("overflow 16"), out.log)
    assertEquals(0, handle.acks)
  }

  @Test
  fun aChunkThatCannotBeReadIsReportedWithItsFormAndEndsTheAttempt() = runTest {
    val out = Out()
    val lane = lane(out)
    lane.bind(Handle())
    lane.send("a")
    lane.send("bad")
    lane.send("b")
    lane.ended(StreamEnd.Lost)
    runCurrent()
    assertEquals(listOf("decoded a", "undecodable cannot read bad TextDeltas"), out.log)
  }

  @Test
  fun aClosedLaneDeliversNothingNotEvenWhatWasAlreadyQueued() = runTest {
    val out = Out()
    val lane = lane(out)
    lane.bind(Handle())
    lane.send("large-1")
    lane.close()
    lane.send("a")
    lane.ended(StreamEnd.Completed)
    runCurrent()
    assertTrue(out.log.isEmpty())
  }
}
