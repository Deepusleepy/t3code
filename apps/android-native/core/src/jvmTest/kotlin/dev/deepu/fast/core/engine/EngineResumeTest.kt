package dev.deepu.fast.core.engine

import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheKey
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.manifest
import dev.deepu.fast.core.persist.paint
import dev.deepu.fast.core.persist.shell
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.assertSameThread
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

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
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    return Triple(rig, thread, lease)
  }

  private fun EngineRig.pongs(): Int = host.sent.count { it.tag == "Pong" }

  @Test
  fun comingBackWithinTheGraceKeepsForegroundHotWithZeroPingsAndDetachesAtGraceOver() = runTest {
    val (rig, thread, lease) = opened()
    val pongsBeforeBg = rig.pongs()
    rig.background()
    rig.pass(3_000)
    assertEquals(1, thread.openStreams)
    thread.happen(lifecycle.event(61))
    rig.pass(3_000)
    assertEquals(61, lease.view.value.live().cursor.value)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(pongsBeforeBg, rig.pongs(), "zero background pings during hot grace")
    val pongs = rig.pongs()
    val before = allocated()
    val cameBackAtMs = testScheduler.currentTime
    rig.foreground()
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    while (rig.pongs() == pongs && testScheduler.currentTime - cameBackAtMs < RESUME_BUDGET_MS) rig.pass(1)
    val spent = allocated() - before
    println("background resume: hot foreground stayed current at 0ms, socket probed ${testScheduler.currentTime - cameBackAtMs} virtual ms after coming to the front, ${spent}B allocated, 0 new connections")
    assertEquals(pongs + 1, rig.pongs(), "the kept socket was not probed within $RESUME_BUDGET_MS ms")
    assertEquals(LinkState.Online, rig.engine.link.value)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(1, rig.host.connections.size)
    assertEquals(listOf<Long?>(null), thread.asks)
    assertEquals(listOf<Long?>(null), rig.shell.asks)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertTrue(spent <= RESUME_BUDGET_BYTES, "coming back allocated $spent B, budget is $RESUME_BUDGET_BYTES B")
    thread.happen(lifecycle.event(62))
    rig.pass(100)
    assertSameThread(thread.expected(), lease.view.value.live())

    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 100)
    assertEquals(0, thread.openStreams)
    assertFalse(rig.host.connections[0].open)
    val sentAfterGrace = rig.host.sent.size
    val pongsAfterGrace = rig.pongs()
    rig.pass(600_000)
    assertEquals(sentAfterGrace, rig.host.sent.size)
    assertEquals(pongsAfterGrace, rig.pongs())
    assertEquals(1, rig.host.connections.size)
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aSocketThatDiedInTheBackgroundIsReplacedAsSoonAsAnotherOpens() = runTest {
    val (rig, thread, lease) = opened()
    rig.background()
    rig.pass(1_000)
    rig.host.faults.drop { it.connection == 0 }
    thread.happen(lifecycle.event(61))
    rig.pass(5_000)
    assertEquals(60, lease.view.value.live().cursor.value)
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.foreground()
    rig.pass(rig.bounds.spareAfterMs - 10)
    assertEquals(1, rig.host.connections.size)
    rig.pass(30)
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
  fun aSocketSilentPastHeartbeatDeadlineDialsReplacementImmediatelyOnForegroundResume() = runTest {
    val (rig, thread, lease) = opened()
    rig.screenOn = true
    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 1_000)
    rig.host.faults.drop { it.connection == 0 }
    thread.happen(lifecycle.event(61))
    rig.pass(rig.bounds.heartbeatDeadMs + 1_000)
    rig.foreground()
    rig.pass(10)
    assertEquals(2, rig.host.connections.size)
    assertFalse(rig.host.connections[0].open)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aShortAppSwitchKeepsTheIdleSocketWhereThatIsCheapAndDialsNothingMeanwhile() = runTest {
    val (rig, thread, lease) = opened()
    rig.screenOn = true
    val awayMs = rig.bounds.backgroundGraceMs + rig.bounds.idleSocketMs
    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 100)
    val received = rig.host.received
    thread.happen(lifecycle.event(61))
    var remaining = rig.bounds.idleSocketMs - 1_100
    while (remaining > 0) {
      val step = minOf(remaining, 20_000L)
      rig.pass(step)
      rig.host.connections[0].heartbeat()
      remaining -= step
    }
    assertEquals(received, rig.host.received, "the app sent something while it was away")
    rig.foreground()
    rig.pass(10)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    assertEquals(1, rig.host.connections.size)

    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 1_000)
    rig.host.killAll()
    rig.pass(5_000)
    assertEquals(LinkState.Offline("paused in the background", null), rig.engine.link.value)
    rig.pass(600_000)
    assertEquals(1, rig.host.connections.size, "a lost idle socket was dialled again")
    rig.foreground()
    rig.pass(100)
    assertEquals(2, rig.host.connections.size)

    rig.background()
    rig.pass(rig.bounds.backgroundGraceMs + 1_000)
    rig.host.killAll()
    rig.pass(5_000)
    rig.foreground()
    rig.pass(100)
    assertEquals(3, rig.host.connections.size, "back within the idle time")

    rig.background()
    rig.pass(awayMs + 100)
    assertFalse(rig.host.connections.last().open)
    for ((metered, screenOn) in listOf(true to true, false to false)) {
      rig.metered = metered
      rig.screenOn = screenOn
      rig.foreground()
      rig.pass(100)
      assertTrue(rig.host.connections.last().open)
      rig.background()
      rig.pass(rig.bounds.backgroundGraceMs + 100)
      assertFalse(rig.host.connections.last().open, "metered: $metered, screen on: $screenOn")
    }
    rig.assertQuiet()
  }

  @Test
  fun pastTheGraceTheSocketIsClosedAndComingBackResumesFromTheStoredCursor() = runTest {
    val (rig, thread, lease) = opened()
    thread.happen(lifecycle.event(61))
    rig.pass(20)
    assertEquals(60, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.background()
    rig.pass(20)
    assertEquals(61, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    rig.pass(rig.bounds.backgroundGraceMs)
    assertFalse(rig.host.connections[0].open)
    assertEquals(LinkState.Offline("paused in the background", null), rig.engine.link.value)
    assertEquals(Freshness.Stale(StaleReason.Paused), lease.view.value.freshness)
    assertSameThread(thread.expected(), lease.view.value.live())
    rig.pass(600_000)
    assertEquals(1, rig.host.connections.size)
    thread.happen(lifecycle.event(62))
    val writes = rig.driver.writes
    rig.foreground()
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
    val lease = rig.engine.lease(T1)
    val other = rig.engine.lease(ThreadId("t2"))
    rig.pass(2_000)
    other.release()
    rig.pass(100)
    assertEquals(1, left.openStreams)
    assertEquals(Freshness.Current, other.view.value.freshness)
    rig.background()
    rig.pass(100)
    assertEquals(0, left.openStreams)
    assertEquals(1, seen.openStreams)
    assertEquals(Freshness.Stale(StaleReason.Paused), other.view.value.freshness)
    assertEquals(Freshness.Current, lease.view.value.freshness)
    val sentBefore = rig.host.sent.size
    left.happen(lifecycle.event(61).let { json(it.toString().replace("\"t1\"", "\"t2\"")) })
    rig.pass(5_000)
    assertEquals(sentBefore, rig.host.sent.size)
    assertEquals(60, assertIs<dev.deepu.fast.core.domain.ThreadState>(other.view.value.state).cursor.value)
    rig.foreground()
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

  private val threadUpdated = Golden.values("shell/thread-updated").first()
  private val unknownThreadPatched = json(Golden.values("shell/thread-patched").first().toString().replace("\"t1\"", "\"t9\""))
  private val identityCleared = Golden.values("shell/refresh-only").first()
  private val identitySet = json(identityCleared.toString().replace("\"workspaceRoot\":\"/work/app\"", "\"workspaceRoot\":\"/work/app\",\"repositoryIdentity\":{\"canonicalKey\":\"k1\"}"))

  private fun EngineRig.listWrites(): Int = driver.stepped.count { it.first == "cache.db" && it.second.trimStart().startsWith("INSERT INTO shell_cache") }

  private suspend fun EngineRig.rowState(): ShellState? = storage.cache.shell(owner)?.state?.let(ModelBlobs.shell::decode)

  private suspend fun EngineRig.rowBasis(): CacheBasis? = storage.cache.shell(owner)?.basis?.let(ModelBlobs.basis::decode)

  private fun EngineRig.configAnswer(delayMs: Long, connection: Int) =
    host.faults.delay(delayMs) { it.connection == connection && (it.tag == "Chunk" || it.tag == "Exit") && (it.text.contains("serverVersion") || it.text.contains("snapshotUnchanged")) }

  private fun EngineRig.shellSubscribes(): List<Int> = host.requests.filter { it.tag == SubscribeWire.SHELL }.map { it.connection }

  private suspend fun TestScope.storedList(): EngineRig {
    val rig = EngineRig(this)
    rig.start()
    rig.pass(1_000)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertNotNull(rig.rowBasis(), "a fresh list from a known host is a resume base")
    return rig
  }

  @Test
  fun theStoredListIsTheFirstCacheReadOfAStart() = runTest {
    val rig = storedList()
    val stored = rig.engine.shell.value.state
    rig.host.refuseUpgrades = 503
    rig.restart()
    var atCompletion: ShellView? = null
    rig.engine.firstListPaint.invokeOnCompletion { atCompletion = rig.engine.shell.value }
    rig.pass(100)
    assertEquals(stored, atCompletion?.state, "the list is published before the first paint completes")
    val opened = rig.driver.stepped.indexOfLast { it.first == "cache.db" && it.second.contains("MIN(gen)") }
    val reads = rig.driver.stepped.drop(opened + 1).filter { it.first == "cache.db" && it.second.trimStart().startsWith("SELECT") }.map { it.second }
    assertTrue(reads.first().contains("FROM shell_cache"), "$reads")
    assertTrue(rig.engine.firstListPaint.isCompleted)
    assertEquals(stored, rig.engine.shell.value.state)
    assertEquals(ViewSource.Paint, rig.engine.shell.value.source)
    rig.assertQuiet()
  }

  @Test
  fun aColdStartWithNothingNewReceivesOnlyTheMarkerAndWritesNothing() = runTest {
    val rig = storedList()
    val writes = rig.listWrites()
    rig.restart()
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertEquals(rig.shell.expected(), rig.engine.shell.value.state)
    assertEquals(writes, rig.listWrites())
    assertTrue(rig.faults.isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun aResumeThatOnlyMovesTheCursorStoresTheNewCursor() = runTest {
    val rig = storedList()
    val writes = rig.listWrites()
    rig.shell.through = 47
    rig.restart()
    rig.pass(2_000)
    assertEquals(Seq(47), rig.engine.shell.value.state?.cursor)
    assertEquals(writes + 1, rig.listWrites())
    assertEquals(Seq(47), rig.rowState()?.cursor)
    rig.restart()
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40, 47), rig.shell.asks)
    assertEquals(writes + 1, rig.listWrites())
    rig.assertQuiet()
  }

  @Test
  fun aStoredListOlderThanTwelveHoursIsShownAndResumesBySequence() = runTest {
    val rig = storedList()
    val stored = rig.engine.shell.value.state
    rig.wallAheadMs = 13L * 60 * 60 * 1000
    rig.host.refuseUpgrades = 503
    rig.restart()
    rig.pass(100)
    assertEquals(stored, rig.engine.shell.value.state)
    assertEquals(ViewSource.Paint, rig.engine.shell.value.source)
    rig.host.refuseUpgrades = null
    rig.pass(60_000)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertTrue(rig.faults.isEmpty(), "an aged base still resumes cleanly by sequence")
    rig.assertQuiet()
  }

  @Test
  fun aStoredListFromAnotherBuildIsReplacedAndNeverMixedWithReplay() = runTest {
    val rig = storedList()
    rig.build = "1.0.0"
    rig.shell.happened += threadUpdated
    rig.restart()
    val seen = ArrayList<ShellView>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.engine.shell.collect { seen += it } }
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40, null), rig.shell.asks)
    assertEquals<List<Pair<StreamKey, StreamFault>>>(listOf(StreamKey.Shell to StreamFault.BaseRefused(BaseMismatch.ServerIdentity)), rig.faults)
    assertEquals(rig.shell.expected(), rig.engine.shell.value.state)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertTrue(seen.none { it.source == ViewSource.Live && it.state?.cursor == Seq(42) && it.state.threads != rig.shell.expected().threads }, "replay was never applied to the stored list")
    assertEquals("1.0.0", rig.rowBasis()?.serverBuild)
    rig.assertQuiet()
  }

  @Test
  fun aReplayNamingAThreadTheStoredListLacksAsksFresh() = runTest {
    val rig = storedList()
    rig.shell.resume = { stream, values ->
      rig.shell.resume = null
      stream.emit(values + unknownThreadPatched + rig.shell.marker())
    }
    rig.restart()
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40, null), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertEquals<List<Pair<StreamKey, StreamFault>>>(listOf(StreamKey.Shell to StreamFault.BaseRefused(BaseMismatch.Sequence)), rig.faults)
    rig.assertQuiet()
  }

  @Test
  fun aListWithARefusedValueIsStoredForDisplayOnly() = runTest {
    val rig = storedList()
    val writes = rig.listWrites()
    rig.shell.happen(unknownThreadPatched)
    rig.shell.happened -= unknownThreadPatched
    rig.pass(100)
    assertNull(rig.rowBasis())
    assertEquals(writes + 1, rig.listWrites())
    val shown = rig.engine.shell.value.state
    assertEquals(shown, rig.rowState())
    rig.host.refuseUpgrades = 503
    rig.restart()
    rig.pass(100)
    assertEquals(shown, rig.engine.shell.value.state)
    assertEquals(ViewSource.Paint, rig.engine.shell.value.source)
    rig.host.refuseUpgrades = null
    rig.pass(60_000)
    assertEquals(listOf<Long?>(null, null), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertNotNull(rig.rowBasis(), "the replacement is a resume base again")
    rig.assertQuiet()
  }

  @Test
  fun anEvictedListRowIsWrittenAgainAtTheNextWritePoint() = runTest {
    val rig = storedList()
    withConnection(rig.temp.paths.cache) { it.execSQL("DELETE FROM shell_cache") }
    rig.storage.cacheEvents.emit(CacheEvent.Evicted(CacheKey(rig.owner, CacheResource.Shell)))
    rig.pass(100)
    assertNull(rig.rowState())
    rig.background()
    rig.pass(100)
    assertEquals(rig.engine.shell.value.state, rig.rowState())
    assertNotNull(rig.rowBasis())
    rig.assertQuiet()
  }

  @Test
  fun aResumeTheHostAnswersWithAnErrorIsNotOfferedAgain() = runTest {
    val rig = storedList()
    rig.shell.resume = { stream, _ ->
      rig.shell.resume = null
      stream.fail(json("""{"_tag":"ShellUnavailable"}"""))
    }
    rig.restart()
    rig.pass(60_000)
    assertEquals(listOf<Long?>(null, 40, null), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertNotNull(rig.engine.shell.value.state)
    rig.assertQuiet()
  }

  @Test
  fun aResumeRefusedBeforeProofIsNotOfferedAgainAfterARestart() = runTest {
    val rig = storedList()
    val stored = rig.rowState()
    val unavailable = json("""{"_tag":"ShellUnavailable"}""")
    rig.shell.resume = { stream, _ ->
      rig.shell.resume = null
      rig.shell.refusal = unavailable
      stream.fail(unavailable)
    }
    rig.configAnswer(5_000, connection = 1)
    rig.restart()
    rig.pass(1_000)
    assertEquals(stored, rig.engine.shell.value.state, "what is shown stays shown")
    rig.pass(5_000)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks.take(2))
    assertNotEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertEquals(stored, rig.engine.shell.value.state, "what is shown stays shown")
    assertNull(rig.rowBasis(), "the refused base is no resume base on disk")
    assertEquals(stored, rig.rowState())
    rig.shell.refusal = null
    val asked = rig.shell.asks.size
    rig.restart()
    rig.pass(2_000)
    assertNull(rig.shell.asks[asked], "the next start asks fresh")
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertNotNull(rig.rowBasis())
    rig.assertQuiet()
  }

  @Test
  fun aResumeFromDiskThatFailsOnTheNextSocketBeforeItsMarkerIsNeverOfferedAgain() = runTest {
    for (failure in listOf("premature end", "deadline")) {
      val rig = storedList()
      rig.shell.happened += threadUpdated
      var resumes = 0
      rig.shell.resume = { stream, values ->
        resumes++
        stream.emit(values)
        if (resumes == 2) {
          rig.shell.answers = false
          if (failure == "premature end") stream.end()
        }
      }
      rig.restart()
      rig.pass(1_000)
      assertEquals(ViewSource.Live, rig.engine.shell.value.source, "$failure: proven from the stored list")
      val after = ArrayList<ShellView>()
      val watching = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.engine.shell.collect { after += it } }
      rig.host.killAll()
      rig.pass(60_000)
      assertEquals(listOf<Long?>(null, 40, 40, null), rig.shell.asks.take(4), failure)
      assertTrue(rig.shell.asks.drop(3).all { it == null }, "$failure: ${rig.shell.asks}")
      assertTrue(after.all { it.state != null }, "$failure: what is shown stays shown")
      watching.cancel()
      rig.shell.answers = true
      rig.shell.resume = null
      val asked = rig.shell.asks.size
      rig.restart()
      rig.pass(2_000)
      assertNull(rig.shell.asks[asked], "$failure: the next start does not offer the failed base from disk")
      assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
      rig.assertQuiet()
      rig.engine.close()
    }
  }

  @Test
  fun aThreadResumeRefusedBeforeProofIsNotOfferedAgainOnTheNextSocketOrAfterARestart() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 74)
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(74, rig.storage.cache.manifest(rig.owner, T1)?.seq)
    val unavailable = json("""{"_tag":"ThreadUnavailable"}""")
    var refused = false
    thread.answerSubscribe = { stream ->
      if (!refused) {
        refused = true
        stream.fail(unavailable)
      }
      true
    }
    rig.configAnswer(5_000, connection = 1)
    rig.restart()
    val lease = rig.engine.lease(T1)
    rig.pass(6_000)
    assertEquals(listOf<Long?>(null, 74, null), thread.asks)
    assertNotEquals(Freshness.Current, lease.view.value.freshness, "no thread came")
    assertNotNull(lease.view.value.state, "what is shown stays shown")
    rig.host.killAll()
    rig.pass(10_000)
    assertTrue(thread.asks.size > 3, "${thread.asks}")
    assertTrue(thread.asks.drop(2).all { it == null }, "the next socket does not offer the refused base: ${thread.asks}")
    val asked = thread.asks.size
    rig.restart()
    val again = rig.engine.lease(T1)
    rig.pass(2_000)
    assertNull(thread.asks[asked], "the next start does not offer the refused base from disk")
    assertEquals(ViewSource.Paint, again.view.value.source, "the paint stays")
    assertNotNull(again.view.value.state)
    rig.assertQuiet()
  }

  @Test
  fun aColdListResumeKeepsTheIdentityRefreshThatArrivedBeforeTheHostWasKnown() = runTest {
    val rig = storedList()
    rig.shell.enrichment = identitySet
    rig.shell.happened += threadUpdated
    var resumed: dev.deepu.fast.core.fakehost.HostStream? = null
    rig.shell.resume = { stream, values ->
      resumed = stream
      stream.emit(values)
    }
    rig.configAnswer(300, connection = 1)
    rig.restart()
    rig.pass(100)
    assertNull(rig.engine.shell.value.state?.projects?.get("p1")?.repositoryIdentity, "nothing is proven yet")
    rig.pass(1_000)
    assertEquals(Freshness.Syncing, rig.engine.shell.value.freshness, "proven, and the marker has not come")
    assertNotNull(resumed).emit(identityCleared, rig.shell.marker())
    rig.pass(1_000)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    val shown = assertNotNull(rig.engine.shell.value.state)
    assertNull(shown.projects["p1"]?.repositoryIdentity, "the later refresh wins")
    assertEquals(Seq(42), shown.cursor)
    assertEquals(shown, rig.rowState())
    rig.assertQuiet()
  }

  @Test
  fun aSessionThatComesUpBeforeTheStoredListIsReadStillResumesBySequence() = runTest {
    for (ordering in listOf("socket, disk, answer", "socket, answer, disk", "socket lost, socket, disk", "socket lost, disk, socket")) {
      val rig = storedList()
      val before = rig.shellSubscribes().size
      val portBefore = rig.portSubscribes.size
      if (ordering == "socket, disk, answer") rig.configAnswer(2_000, connection = 1)
      rig.restart()
      rig.disk.holding = true
      rig.pass(500)
      assertEquals(if (ordering == "socket, disk, answer") LinkState.Connecting else LinkState.Online, rig.engine.link.value, ordering)
      assertTrue(rig.host.connections.last().open, ordering)
      if (ordering == "socket lost, socket, disk") {
        rig.host.killAll()
        rig.pass(5_000)
        assertEquals(LinkState.Online, rig.engine.link.value, ordering)
      }
      if (ordering == "socket lost, disk, socket") {
        rig.host.refuseUpgrades = 503
        rig.host.killAll()
        rig.pass(100)
        assertTrue(rig.engine.link.value is LinkState.Offline, ordering)
      }
      assertEquals(before, rig.shellSubscribes().size, "$ordering: nothing is asked before the row was read")
      rig.disk.release()
      rig.pass(5_000)
      if (ordering == "socket lost, disk, socket") {
        assertEquals(emptyList(), rig.portSubscribes.drop(portBefore), "$ordering: nothing is asked on a socket that died")
        rig.host.refuseUpgrades = null
        rig.pass(30_000)
      }
      assertEquals(listOf(SubscribeWire.SHELL to false), rig.portSubscribes.drop(portBefore).filter { it.first == SubscribeWire.SHELL }, ordering)
      assertEquals(listOf<Long?>(null, 40), rig.shell.asks, ordering)
      assertEquals(listOf(rig.host.connections.last().index), rig.shellSubscribes().drop(before), ordering)
      assertEquals(Freshness.Current, rig.engine.shell.value.freshness, ordering)
      rig.assertQuiet()
      rig.engine.close()
      rig.storage.close()
    }
  }

  @Test
  fun aStoredListReadAfterTheGrantWasRefusedIsNeverShown() = runTest {
    val rig = storedList()
    rig.restart()
    val seen = ArrayList<ShellView>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.engine.shell.collect { seen += it } }
    rig.disk.holding = true
    val forget = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { rig.storage.forgetHost(EnvironmentId("e1")) }
    rig.pass(100)
    rig.disk.release()
    forget.join()
    rig.pass(1_000)
    assertTrue(seen.all { it.state == null }, "$seen")
    assertTrue(rig.engine.firstListPaint.isCompleted)
    rig.assertQuiet()
  }

  @Test
  fun aRefusedListWhoseDeletionFailedNeverPaintsAgainWhenTheGrantReopensOffline() = runTest {
    val rig = storedList()
    withConnection(rig.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON shell_cache BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    rig.shell.refusal = json("""{"_tag":"EnvironmentAuthorizationError"}""")
    rig.host.killAll()
    rig.pass(2_000)
    assertEquals(Freshness.Forbidden, rig.engine.shell.value.freshness)
    assertNull(rig.engine.shell.value.state)
    rig.host.refuseUpgrades = 503
    rig.reopen()
    rig.pass(1_000)
    assertNull(rig.engine.shell.value.state, "the refused list paints again")
    rig.assertQuiet()
  }

  @Test
  fun aFreshSnapshotThatCompletesBeforeServerConfigStillStoresAResumeBaseWithOneWrite() = runTest {
    val rig = EngineRig(this)
    rig.configAnswer(500, connection = 0)
    rig.start()
    rig.pass(200)
    assertNull(rig.engine.shell.value.state)
    assertEquals(0, rig.listWrites(), "the host has not said who it is")
    rig.pass(1_000)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertEquals(1, rig.listWrites())
    assertNotNull(rig.rowBasis())
    rig.restart()
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    assertEquals(1, rig.listWrites())
    rig.assertQuiet()
  }

  @Test
  fun aCloseWhileTheListWriteIsStillEncodingWaitsForItToReachTheCache() = runTest {
    val rig = storedList()
    val writes = rig.listWrites()
    rig.shell.happen(threadUpdated)
    rig.pass(50)
    rig.decode.holding = true
    rig.background()
    rig.pass(100)
    assertEquals(writes, rig.listWrites(), "the write is still encoding")
    val closed = backgroundScope.launch { rig.engine.close() }
    rig.pass(100)
    assertFalse(closed.isCompleted, "a clean close waits for the write on its way")
    rig.decode.release()
    rig.pass(100)
    assertTrue(closed.isCompleted)
    assertEquals(writes + 1, rig.listWrites())
    assertNotNull(rig.rowBasis())
  }

  @Test
  fun aCloseQueuedBehindAListChangeInTheSameTurnStoresTheChange() = runTest {
    val rig = storedList()
    val writes = rig.listWrites()
    rig.owners.holding = true
    rig.shell.happen(threadUpdated)
    rig.pass(50)
    val closed = backgroundScope.launch { rig.engine.close() }
    rig.testRunCurrent()
    rig.owners.release()
    rig.pass(1_000)
    assertTrue(closed.isCompleted)
    assertEquals(writes + 1, rig.listWrites(), "the change handled in the close's turn is stored")
    assertEquals(rig.shell.expected(), rig.rowState())
  }

  @Test
  fun aResumeThatFailsAfterProofAndBeforeTheMarkerAsksFreshAndKeepsTheList() = runTest {
    resumeCutAfterProof(byTheHost = true)
  }

  @Test
  fun aResumeCutBySocketLossAfterProofAndBeforeTheMarkerOffersTheBaseAgain() = runTest {
    resumeCutAfterProof(byTheHost = false)
  }

  private suspend fun TestScope.resumeCutAfterProof(byTheHost: Boolean) {
    val rig = storedList()
    rig.shell.happened += threadUpdated
    var resumed: dev.deepu.fast.core.fakehost.HostStream? = null
    rig.shell.resume = { stream, values: List<JsonElement> ->
      rig.shell.resume = null
      resumed = stream
      stream.emit(values)
    }
    rig.restart()
    rig.pass(1_000)
    assertEquals(Freshness.Syncing, rig.engine.shell.value.freshness)
    assertEquals(ViewSource.Live, rig.engine.shell.value.source, "proven from the stored list")
    assertNotNull(rig.engine.shell.value.state)
    val after = ArrayList<ShellView>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.engine.shell.collect { after += it } }
    if (byTheHost) assertNotNull(resumed).end() else rig.host.killAll()
    rig.pass(60_000)
    assertTrue(after.all { it.state != null }, "what is shown stays shown")
    assertEquals(listOf<Long?>(null, 40, if (byTheHost) null else 40), rig.shell.asks)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    assertEquals(rig.shell.expected(), rig.engine.shell.value.state)
    rig.assertQuiet()
  }

  @Test
  fun shellAndThreadSendTheStoredLogAndReplaceAReusedSequenceAfterRestore() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 40)
    rig.shell.snapshot = rig.shell.snapshot.replacing("snapshot", "eventLogId", value = "old")
    thread.current = lifecycle.snapshot.replacing("eventLogId", value = "old")
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals("old", rig.rowBasis()?.eventLogId)
    assertEquals("old", rig.storage.cache.manifests(rig.owner)[T1]?.eventLogId)
    thread.replays = false
    thread.current = lifecycle.snapshot.replacing("eventLogId", value = "restored")
      .replacing("projection", "thread", "title", value = "Restored title")
    rig.shell.snapshot = rig.shell.snapshot.replacing("snapshot", "eventLogId", value = "restored")
    rig.shell.resume = { stream, _ ->
      stream.emit(rig.shell.snapshot, rig.shell.marker())
    }
    rig.restart()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals("old", thread.requests.last().string("eventLogId"))
    assertEquals("old", rig.host.requests.last { it.tag == SubscribeWire.SHELL }.payload.string("eventLogId"))
    assertEquals("Restored title", lease.view.value.live().meta.title)
    assertEquals("restored", rig.rowBasis()?.eventLogId)
    assertEquals("restored", rig.storage.cache.manifests(rig.owner)[T1]?.eventLogId)
    rig.assertQuiet()
  }

  @Test
  fun aMatchingThreadMarkerOmitsTheLogAndAcceptsReplayWithoutAnotherRequest() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 40)
    thread.answerSubscribe = { stream ->
      stream.emit(lifecycle.snapshot, HostWire.threadSynchronized.replacing("eventLogId", value = "same"))
      true
    }
    rig.start()
    rig.engine.lease(T1)
    rig.pass(2_000)
    thread.answerSubscribe = null
    thread.happened += lifecycle.event(41)
    rig.restart()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(listOf<Long?>(null, 40), thread.asks)
    assertEquals("same", thread.requests.last().string("eventLogId"))
    assertEquals(Freshness.Current, lease.view.value.freshness)
    assertEquals(Seq(41), lease.view.value.live().cursor)
    assertEquals("same", rig.storage.cache.manifests(rig.owner)[T1]?.eventLogId)
    rig.assertQuiet()
  }

  @Test
  fun aMatchingShellMarkerWithoutALogCommitsAReplayedDeletionForAClosedThread() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 40)
    rig.shell.snapshot = rig.shell.snapshot.replacing("snapshot", "eventLogId", value = "same")
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    lease.release()
    assertNotNull(rig.storage.cache.resumeBase(rig.owner, T1))
    val deleted = Golden.values("shell/thread-removed").first().replacing("deleted", value = true).at(51)
    rig.shell.snapshot = rig.shell.snapshot.replacing("snapshot", "threads", value = JsonArray(emptyList()))
      .replacing("snapshot", "snapshotSequence", value = 51)
    rig.shell.resume = { stream, _ -> stream.emit(deleted, rig.shell.marker()) }
    rig.restart()
    rig.pass(2_000)
    assertNull(rig.storage.cache.manifest(rig.owner, T1))
    assertNull(rig.storage.cache.paint(rig.owner, T1))
    assertNull(rig.storage.cache.resumeBase(rig.owner, T1))
    assertEquals(1, thread.asks.size)
    assertEquals(listOf<Long?>(null, 40), rig.shell.asks)
    assertEquals("same", rig.host.requests.last { it.tag == SubscribeWire.SHELL }.payload.string("eventLogId"))
    assertEquals("same", rig.rowBasis()?.eventLogId)
    assertEquals(Freshness.Current, rig.engine.shell.value.freshness)
    rig.assertQuiet()
  }
}
