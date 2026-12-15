package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.assertSameThread
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** The app leaving the front and coming back: the socket kept, the socket dead, the socket given up, and threads nobody is looking at. */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class EngineResumeTest {
  private val lifecycle = Trace("lifecycle")
  private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun allocated(): Long {
    check(threads.isThreadAllocatedMemorySupported) { "this JVM cannot count allocated bytes, so the budget cannot be measured" }
    return threads.getThreadAllocatedBytes(Thread.currentThread().id)
  }

  private suspend fun TestScope.opened(): Triple<EngineRig, HostThread, ThreadLease> {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.open(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    return Triple(rig, thread, lease)
  }

  private fun EngineRig.pongs(): Int = host.sent.count { it.tag == "Pong" }

  @Test
  fun comingBackWithinTheGraceKeepsTheSocketAndAsksForNothingAgain() = runTest {
    val (rig, thread, lease) = opened()
    rig.engine.background()
    rig.pass(3_000)
    thread.happen(lifecycle.event(61))
    rig.pass(3_000)
    assertSameThread(thread.expected(), lease.view.value.live())
    val requests = rig.host.requests.size
    val writes = rig.driver.writes
    val pongs = rig.pongs()
    val before = allocated()
    val cameBackAtMs = testScheduler.currentTime
    rig.engine.foreground()
    while (rig.pongs() == pongs && testScheduler.currentTime - cameBackAtMs < RESUME_BUDGET_MS) rig.pass(1)
    val spent = allocated() - before
    println("background resume: socket trusted again ${testScheduler.currentTime - cameBackAtMs} virtual ms after coming to the front, ${spent}B allocated, 0 requests, 0 new connections")
    assertEquals(pongs + 1, rig.pongs(), "the kept socket was not probed within $RESUME_BUDGET_MS ms")
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, rig.host.connections.size)
    assertEquals(requests, rig.host.requests.size)
    assertEquals(listOf<Long?>(null), thread.asks)
    assertEquals(listOf<Long?>(null), rig.shell.asks)
    assertEquals(writes, rig.driver.writes)
    assertTrue(spent <= RESUME_BUDGET_BYTES, "coming back allocated $spent B, budget is $RESUME_BUDGET_BYTES B")
    thread.happen(lifecycle.event(62))
    rig.pass(100)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aSocketThatDiedInTheBackgroundFailsItsProbeAndIsReplacedAtOnce() = runTest {
    val (rig, thread, lease) = opened()
    rig.engine.background()
    rig.pass(1_000)
    rig.host.faults.drop { it.connection == 0 }
    thread.happen(lifecycle.event(61))
    rig.pass(5_000)
    assertEquals(60, lease.view.value.live().cursor.value)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.engine.foreground()
    rig.pass(rig.bounds.probeMs - 100)
    assertEquals(1, rig.host.connections.size)
    rig.pass(200)
    assertEquals(2, rig.host.connections.size)
    assertFalse(rig.host.connections[0].open)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertEquals(listOf<Long?>(null, 60), thread.asks)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun pastTheGraceTheSocketIsClosedAndComingBackResumesFromTheStoredCursor() = runTest {
    val (rig, thread, lease) = opened()
    thread.happen(lifecycle.event(61))
    rig.pass(20)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.engine.background()
    rig.pass(20)
    assertEquals(61, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.pass(rig.bounds.backgroundGraceMs)
    assertFalse(rig.host.connections[0].open)
    assertEquals(LinkState.Offline("paused in the background", null), rig.engine.link.value)
    assertEquals(Freshness.Stale(StaleReason.Offline), lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    rig.pass(600_000)
    assertEquals(1, rig.host.connections.size)
    thread.happen(lifecycle.event(62))
    val writes = rig.driver.writes
    rig.engine.foreground()
    rig.pass(RESUME_BUDGET_MS)
    assertEquals(2, rig.host.connections.size)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(listOf<Long?>(null, 61), thread.asks)
    assertSameThread(thread.expected(), lease.view.value.live())
    rig.pass(2_000)
    assertTrue(rig.driver.writes - writes <= 5, "the resume took ${rig.driver.writes - writes} writes")
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aThreadNobodyIsLookingAtStopsStreamingInTheBackgroundAndResumesInFront() = runTest {
    val rig = EngineRig(this)
    val seen = rig.thread(lifecycle, through = 60)
    val left = rig.thread(lifecycle, through = 60, id = ThreadId("t2"))
    rig.start()
    val lease = rig.engine.open(T1)
    val other = rig.engine.open(ThreadId("t2"))
    rig.pass(2_000)
    other.release()
    rig.pass(100)
    assertEquals(1, left.openStreams)
    assertEquals(Freshness.Current, other.view.value.freshness)
    rig.engine.background()
    rig.pass(100)
    assertEquals(0, left.openStreams)
    assertEquals(1, seen.openStreams)
    assertEquals(Freshness.Stale(StaleReason.Paused), other.view.value.freshness)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    left.happen(lifecycle.event(61).let { json(it.toString().replace("\"t1\"", "\"t2\"")) })
    rig.pass(5_000)
    assertEquals(60, assertIs<dev.deepu.fast.core.domain.ThreadState>(other.view.value.state).cursor.value)
    rig.engine.foreground()
    rig.pass(100)
    assertEquals(listOf<Long?>(null, 60), left.asks)
    assertEquals(listOf<Long?>(null), seen.asks)
    assertEquals(1, rig.host.connections.size)
    assertEquals(Freshness.Current, other.view.value.freshness)
    assertSameThread(left.expected(), assertIs(other.view.value.state))
    assertNull(rig.faults.firstOrNull())
    rig.assertQuiet()
  }

  private companion object {
    const val RESUME_BUDGET_MS = 65L
    const val RESUME_BUDGET_BYTES = 1L * 1024 * 1024
  }
}
