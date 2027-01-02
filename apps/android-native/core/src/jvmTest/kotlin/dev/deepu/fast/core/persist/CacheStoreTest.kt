package dev.deepu.fast.core.persist

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class CacheStoreTest {
  private val t1 = ThreadId("t1")
  private val t2 = ThreadId("t2")
  private val t3 = ThreadId("t3")

  private fun bytes(vararg values: Int) = Blob.adopt(ByteArray(values.size) { values[it].toByte() })

  private fun sized(size: Int, fill: Int) = Blob.adopt(ByteArray(size) { fill.toByte() })

  private class Opened(val storage: Storage, val owner: Owner, val driver: CountingDriver, val temp: TempStorage) {
    val cache get() = storage.cache
    private val log = CacheEvents(storage)
    val events get() = log.all
  }

  private suspend fun TestScope.opened(budget: CacheBudget = CacheBudget(), scope: CoroutineScope = backgroundScope): Opened {
    val driver = CountingDriver()
    val temp = TempStorage()
    val storage = temp.open(scope, StandardTestDispatcher(testScheduler), driver = driver, budget = budget)
    return Opened(storage, storage.pair("e1").owner, driver, temp)
  }

  private fun base(owner: Owner, thread: ThreadId, revision: Long, seq: Long, paint: Blob? = bytes(revision.toInt()), resume: Blob = bytes(revision.toInt(), 0)) =
    CacheChange.ThreadBase(owner, thread, revision, bytes(7), seq, paint, resume)

  @Test
  fun aBaseWithoutAPartToShowFirstIsStoredOnceCountedOnceAndShownWhole() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 40, paint = sized(1_000, 1), resume = sized(3_000, 2)))
    s.cache.flush()
    assertEquals(StoredPart(sized(1_000, 1), null), s.cache.paint(s.owner, t1, ::StoredPart))
    s.cache.submit(base(s.owner, t1, revision = 2, seq = 41, paint = null, resume = sized(3_000, 3)))
    s.cache.flush()
    assertEquals(StoredPart(sized(3_000, 3), 41), s.cache.paint(s.owner, t1, ::StoredPart))
    assertEquals(3_001L, s.cache.manifest(s.owner, t1)?.bytes)
    s.storage.close()
  }

  private data class StoredPart(val state: Blob, val resumesAt: Long?) {
    constructor(paint: StoredPaint) : this(paint.state, paint.base?.seq)
  }

  @Test
  fun aBaseThatCannotBeResumedIsStillShown() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 40, paint = null, resume = bytes(4)))
    s.cache.submit(base(s.owner, t2, revision = 1, seq = 40, paint = bytes(5), resume = bytes(6)))
    s.cache.flush()
    for (thread in listOf(t1, t2)) s.cache.submit(CacheChange.ThreadUnresumable(s.owner, thread, 2))
    s.cache.flush()
    for ((thread, shown) in listOf(t1 to bytes(4), t2 to bytes(5))) {
      assertEquals(StoredPart(shown, null), s.cache.paint(s.owner, thread, ::StoredPart))
      assertNull(s.cache.resumeBase(s.owner, thread))
      assertNull(s.cache.manifest(s.owner, thread)?.seq)
      assertEquals(shown.size.toLong(), s.cache.manifest(s.owner, thread)?.bytes)
    }
    s.storage.close()
  }

  @Test
  fun aNewerBaseStillWaitingForTheDiskIsShownWhenItCannotBeResumed() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 40, paint = null, resume = bytes(4)))
    s.cache.submit(base(s.owner, t2, revision = 1, seq = 40, paint = bytes(5), resume = bytes(6)))
    s.cache.flush()
    s.cache.submit(base(s.owner, t1, revision = 2, seq = 41, paint = null, resume = sized(3, 7)))
    s.cache.submit(base(s.owner, t2, revision = 2, seq = 41, paint = sized(2, 8), resume = bytes(9)))
    s.cache.submit(base(s.owner, t3, revision = 2, seq = 41, paint = null, resume = bytes(10)))
    for (revision in 3L..4L) for (thread in listOf(t1, t2, t3)) s.cache.submit(CacheChange.ThreadUnresumable(s.owner, thread, revision))
    s.cache.flush()
    for ((thread, shown) in listOf(t1 to sized(3, 7), t2 to sized(2, 8), t3 to bytes(10))) {
      assertEquals(StoredPart(shown, null), s.cache.paint(s.owner, thread, ::StoredPart))
      assertNull(s.cache.resumeBase(s.owner, thread))
      assertEquals(shown.size.toLong(), s.cache.manifest(s.owner, thread)?.bytes)
    }
    s.storage.close()
  }

  @Test
  fun aStoredModelLargerThanAnAndroidRowWindowReadsBackWhole() = runTest {
    val s = opened()
    val large = Blob.adopt(ByteArray(5 * 1024 * 1024 + 3) { (it * 31).toByte() })
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 40, paint = large, resume = large))
    s.cache.submit(CacheChange.Shell(s.owner, 2, bytes(9), large))
    s.cache.flush()
    assertEquals(large, s.cache.paint(s.owner, t1))
    assertEquals(large, s.cache.resumeBase(s.owner, t1)?.resume)
    assertEquals(large, s.cache.shell(s.owner)?.state)
    s.storage.close()
  }

  @Test
  fun theWriterAcknowledgesExactlyTheRevisionItCommitted() = runTest {
    val s = opened()
    val key = CacheKey(s.owner, CacheResource.Thread(t1))
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 10))
    s.cache.submit(base(s.owner, t1, 2, 2, paint = bytes(2)))
    s.cache.submit(base(s.owner, t1, 3, 3, paint = bytes(3)))
    s.cache.flush()
    assertEquals(listOf<CacheEvent>(CacheEvent.Durable(key, 3)), s.events)
    assertEquals(bytes(3), s.cache.paint(s.owner, t1))
    s.storage.close()
  }

  @Test
  fun aDeletionFencesLateCommits() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 5, seq = 10))
    s.cache.flush()
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 6))
    s.cache.submit(base(s.owner, t1, revision = 4, seq = 9))
    s.cache.flush()
    s.cache.submit(base(s.owner, t1, 5, 5))
    s.cache.submit(CacheChange.ThreadUnresumable(s.owner, t1, 7))
    s.cache.flush()
    assertNull(s.cache.paint(s.owner, t1), "a late write never brings a deleted thread back")
    assertNull(s.cache.manifest(s.owner, t1))
    s.storage.close()
  }

  @Test
  fun snapshotsMigrateWithoutDiscardingThreadsAndFollowTheGrant() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 10))
    s.storage.close()
    withConnection(s.temp.paths.cache) {
      it.execSQL("DROP TABLE host_snapshot")
      it.execSQL("PRAGMA user_version=5")
    }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val upgraded = s.temp.open(backgroundScope, dispatcher)
    assertEquals(10L, upgraded.cache.resumeBase(s.owner, t1)?.seq)
    for (kind in SnapshotKind.entries) upgraded.cache.save(s.owner, kind, bytes(4))
    upgraded.close()
    val reopened = s.temp.open(backgroundScope, dispatcher)
    for (kind in SnapshotKind.entries) assertEquals(bytes(4), reopened.cache.snapshot(s.owner, kind))
    val next = reopened.pair("e1").owner
    for (kind in SnapshotKind.entries) {
      reopened.cache.save(s.owner, kind, bytes(7))
      assertNull(reopened.cache.snapshot(s.owner, kind))
      assertNull(reopened.cache.snapshot(next, kind))
    }
    reopened.close()
  }

  @Test
  fun anotherGrantNeverSeesTheOldGrantsCache() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 10))
    s.cache.flush()
    val repaired = s.storage.pair("e1").owner
    assertNull(s.cache.resumeBase(repaired, t1))
    assertNull(s.cache.resumeBase(s.owner, t1), "re-pair drops the old grant's rows")
    s.cache.submit(base(s.owner, t1, revision = 2, seq = 11))
    s.cache.flush()
    assertNull(s.cache.resumeBase(s.owner, t1), "and refuses its late writes")
    s.storage.close()
  }

  @Test
  fun theLeastRecentlyOpenedThreadsGoFirstWhenOverTheByteCap() = runTest {
    val s = opened(CacheBudget(maxBytes = 2_500, maxThreads = 100))
    s.cache.opened(s.owner, t1, atMs = 300)
    s.cache.opened(s.owner, t2, atMs = 100)
    s.cache.opened(s.owner, t3, atMs = 200)
    s.cache.submit(base(s.owner, t1, 1, 1, paint = sized(1_000, 1), resume = bytes(1)))
    s.cache.submit(base(s.owner, t2, 1, 1, paint = sized(1_000, 2), resume = bytes(1)))
    s.cache.flush()
    s.cache.submit(base(s.owner, t3, 1, 1, paint = sized(1_000, 3), resume = bytes(1)))
    s.cache.flush()
    assertNull(s.cache.resumeBase(s.owner, t2), "evicting a resume base invalidates that resume")
    assertTrue(s.cache.resumeBase(s.owner, t1) != null && s.cache.resumeBase(s.owner, t3) != null)
    assertTrue(CacheEvent.Evicted(CacheKey(s.owner, CacheResource.Thread(t2))) in s.events)
    s.storage.close()
  }

  @Test
  fun theCountCapHoldsToo() = runTest {
    val s = opened(CacheBudget(maxBytes = Long.MAX_VALUE, maxThreads = 2))
    for ((index, thread) in listOf(t1, t2, t3).withIndex()) {
      s.cache.opened(s.owner, thread, atMs = index.toLong())
      s.cache.submit(base(s.owner, thread, 1, 1))
      s.cache.flush()
    }
    assertNull(s.cache.manifest(s.owner, t1))
    assertEquals(listOf(t2, t3), listOf(t1, t2, t3).filter { s.cache.manifest(s.owner, it) != null })
    s.storage.close()
  }

  @Test
  fun aColdStartOpensOnlyTheReaderAndTheWriterOpensOnFirstWrite() = runTest {
    val temp = TempStorage()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val owner = temp.open(backgroundScope, dispatcher).run { pair("e1").owner.also { close() } }
    val driver = CountingDriver()
    val storage = temp.open(backgroundScope, dispatcher, driver = driver)
    assertEquals(mapOf("user.db" to 1, "cache.db" to 1), driver.opens)
    storage.cache.paint(owner, t1)
    assertEquals(1, driver.opens["cache.db"])
    storage.cache.opened(owner, t1, 1)
    storage.cache.flush()
    storage.cache.opened(owner, t1, 2)
    storage.cache.flush()
    assertEquals(2, driver.opens["cache.db"])
    storage.close()
  }

  @Test
  fun aCachedOpenWritesOneRowAndAResumeStaysInBudget() = runTest {
    val s = opened()
    s.cache.opened(s.owner, t1, 1)
    s.cache.flush()
    var before = s.driver.writes
    s.cache.opened(s.owner, t1, 2)
    s.cache.flush()
    assertEquals(1, s.driver.writes - before)
    before = s.driver.writes
    s.cache.opened(s.owner, t1, 3)
    s.cache.submit(base(s.owner, t1, 1, 50))
    s.cache.submit(base(s.owner, t1, 2, 2, paint = bytes(9)))
    s.cache.flush()
    assertTrue(s.driver.writes - before <= 5, "resume wrote ${s.driver.writes - before} statements")
    s.storage.close()
  }

  @Test
  fun aBlobFromAnotherFormatReadsAsAMissAndSaysSo() = runTest {
    val s = opened()
    val v1 =
      object : BlobCodec<String> {
        override fun encode(value: String) = BlobWriter(1).apply { string(value) }.toBlob()

        override fun decode(blob: Blob) = BlobReader(blob, 1).run { string().also { end() } }
      }
    val v2 =
      object : BlobCodec<String> {
        override fun encode(value: String) = BlobWriter(2).apply { string(value) }.toBlob()

        override fun decode(blob: Blob) = BlobReader(blob, 2).run { string().also { end() } }
      }
    s.cache.submit(base(s.owner, t1, 1, 1, paint = v1.encode("old layout")))
    s.cache.flush()
    assertEquals("old layout", s.cache.paint(s.owner, t1) { v1.decode(it.state) })
    assertNull(s.cache.paint(s.owner, t1) { v2.decode(it.state) })
    assertTrue(s.events.any { it is CacheEvent.Unreadable && it.key == CacheKey(s.owner, CacheResource.Thread(t1)) })
    s.storage.close()
  }

  @Test
  fun anErrorInsideTheWriterFailsEveryFlushInsteadOfHanging() = runTest {
    val handled = ArrayList<Throwable>()
    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, failure -> handled += failure })
    val s = opened(scope = scope)
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1))
    s.cache.flush()
    val boom = AssertionError("writer bug")
    s.driver.failNextWrite = boom
    s.cache.submit(base(s.owner, t1, 2, 2, paint = bytes(2)))
    assertEquals("writer bug", runCatching { withTimeout(10_000) { s.cache.flush() } }.exceptionOrNull()?.message)
    assertEquals("writer bug", runCatching { withTimeout(10_000) { s.cache.flush() } }.exceptionOrNull()?.message)
    assertEquals("writer bug", runCatching { s.cache.submit(base(s.owner, t1, 3, 3, paint = bytes(3))) }.exceptionOrNull()?.message)
    assertEquals(listOf<Throwable>(boom), handled)
  }

  @Test
  fun eventsWaitForTheirReaderWithoutHoldingUpWrites() = runTest {
    val s = opened()
    for (revision in 1L..3L) {
      s.cache.submit(base(s.owner, t1, revision, revision, paint = bytes(revision.toInt())))
      s.cache.flush()
    }
    assertEquals(bytes(3), s.cache.paint(s.owner, t1))
    val key = CacheKey(s.owner, CacheResource.Thread(t1))
    assertEquals((1L..3L).map { CacheEvent.Durable(key, it) }, s.events)
    s.storage.close()
  }

  @Test
  fun aFailedDeletionReadsAsGoneAndItsRetryCommits() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.flush()
    assertTrue(s.events.any { it is CacheEvent.WriteFailed })
    assertNull(s.cache.resumeBase(s.owner, t1), "a deletion that failed must not leave the deleted base readable")
    assertNull(s.cache.paint(s.owner, t1))
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1))
    s.cache.flush()
    assertNull(s.cache.paint(s.owner, t1), "the fence still holds against older output")
    withConnection(s.temp.paths.cache) { it.execSQL("DROP TRIGGER no_delete") }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.flush()
    assertEquals(CacheEvent.Durable(CacheKey(s.owner, CacheResource.Thread(t1)), 2), s.events.last())
    assertNull(s.cache.manifest(s.owner, t1))
    s.cache.submit(base(s.owner, t1, revision = 3, seq = 5))
    s.cache.flush()
    assertEquals(5L, s.cache.resumeBase(s.owner, t1)?.seq, "a newer base after the repaired deletion reads again")
    s.storage.close()
  }

  @Test
  fun aFailedRetirementStillHidesTheOldGrantAndFinishesOnTheNextWrite() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_paint BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    val fresh = s.storage.pair("e1").owner
    s.cache.flush()
    assertTrue(s.events.any { it is CacheEvent.WriteFailed && it.retiring == setOf(fresh.env) })
    assertNull(s.cache.paint(s.owner, t1), "the retired grant's rows must not be readable")
    assertEquals(emptyMap(), s.cache.manifests(s.owner))
    withConnection(s.temp.paths.cache) { it.execSQL("DROP TRIGGER no_delete") }
    s.cache.opened(fresh, t2, 1)
    s.cache.flush()
    var left = -1L
    withConnection(s.temp.paths.cache) { connection -> connection.prepare("SELECT (SELECT COUNT(*) FROM thread_paint) + (SELECT COUNT(*) FROM thread_resume)").use { it.step(); left = it.getLong(0) } }
    assertEquals(0L, left)
    s.storage.close()
  }

  @Test
  fun shellsCountAgainstTheByteCapAndCanBeEvicted() = runTest {
    val s = opened(CacheBudget(maxBytes = 8, maxThreads = 100))
    s.cache.submit(CacheChange.Shell(s.owner, 1, sized(5, 1), sized(5, 2)))
    s.cache.flush()
    assertNull(s.cache.shell(s.owner), "the basis counts toward the cap with the state")
    assertTrue(CacheEvent.Evicted(CacheKey(s.owner, CacheResource.Shell)) in s.events)
    s.storage.close()
  }

  @Test
  fun aBaseWrittenBeforeItsFirstOpenOutlivesOlderThreads() = runTest {
    val s = opened(CacheBudget(maxBytes = 2_500, maxThreads = 100))
    s.cache.opened(s.owner, t1, atMs = 100)
    s.cache.opened(s.owner, t2, atMs = 50)
    s.cache.submit(base(s.owner, t1, 1, 1, paint = sized(1_000, 1), resume = bytes(1)))
    s.cache.submit(base(s.owner, t2, 1, 1, paint = sized(1_000, 2), resume = bytes(1)))
    s.cache.flush()
    s.cache.submit(base(s.owner, t3, 1, 1, paint = sized(1_000, 3), resume = bytes(1)))
    s.cache.flush()
    assertNull(s.cache.manifest(s.owner, t2))
    assertTrue(s.cache.manifest(s.owner, t3) != null)
    s.storage.close()
  }

  @Test
  fun aNewCopyOpenedLongerAgoThanEveryOtherIsTheOneThatDoesNotFit() = runTest {
    val s = opened(CacheBudget(maxBytes = 2_500, maxThreads = 100))
    s.cache.opened(s.owner, t1, atMs = 1_000)
    s.cache.opened(s.owner, t2, atMs = 900)
    s.cache.submit(base(s.owner, t1, 1, 1, paint = sized(1_000, 1), resume = bytes(1)))
    s.cache.submit(base(s.owner, t2, 1, 1, paint = sized(1_000, 2), resume = bytes(1)))
    s.cache.flush()
    s.cache.opened(s.owner, t3, atMs = 100)
    s.cache.submit(base(s.owner, t3, 1, 1, paint = sized(1_000, 3), resume = bytes(1)))
    s.cache.flush()
    assertTrue(s.cache.manifest(s.owner, t1) != null && s.cache.manifest(s.owner, t2) != null)
    assertNull(s.cache.manifest(s.owner, t3))
    s.storage.close()
  }

  @Test
  fun manifestLookupsReadOnlyTheManifestTableByItsKey() = runTest {
    val s = opened()
    for ((index, thread) in listOf(t1, t2, t3).withIndex()) s.cache.submit(base(s.owner, thread, 1, index.toLong()))
    s.cache.opened(s.owner, t2, 9)
    s.cache.flush()
    assertEquals(mapOf(t1 to 0L, t2 to 1L, t3 to 2L), s.cache.manifests(s.owner).mapValues { it.value.seq })
    assertEquals(9L, s.cache.manifests(s.owner).getValue(t2).lastOpenMs)
    s.storage.close()
    val plan = ArrayList<String>()
    withConnection(s.temp.paths.cache) { connection -> connection.prepare("EXPLAIN QUERY PLAN ${CacheStore.MANIFESTS}").use { while (it.step()) plan += it.getText(3) } }
    assertEquals(1, plan.size, plan.joinToString())
    assertTrue(plan.single().startsWith("SEARCH thread_meta USING PRIMARY KEY"), plan.joinToString())
  }

  private fun rows(path: String, thread: ThreadId): Long {
    var count = -1L
    withConnection(path) { connection ->
      connection.prepare("SELECT (SELECT COUNT(*) FROM thread_paint WHERE thread = ?) + (SELECT COUNT(*) FROM thread_resume WHERE thread = ?) + (SELECT COUNT(*) FROM thread_meta WHERE thread = ?)").use {
        for (index in 1..3) it.bindText(index, thread.value)
        it.step()
        count = it.getLong(0)
      }
    }
    return count
  }

  @Test
  fun aFailedReplacementNeverBringsTheDeletedCursorBack() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 100))
    s.cache.flush()
    withConnection(s.temp.paths.cache) {
      it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END")
      it.execSQL("CREATE TRIGGER no_replace BEFORE UPDATE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END")
    }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.flush()
    s.cache.submit(base(s.owner, t1, revision = 3, seq = 300))
    s.cache.flush()
    s.cache.submit(CacheChange.ThreadUnresumable(s.owner, t1, 4))
    s.cache.flush()
    assertNull(s.cache.resumeBase(s.owner, t1), "only a committed base may bring the thread back")
    assertNull(s.cache.paint(s.owner, t1))
    assertNull(s.cache.manifest(s.owner, t1))
    s.storage.close()
  }

  @Test
  fun aFailedDeletionIsRetriedWithTheNextWrite() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 100))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("DROP TRIGGER no_delete") }
    s.cache.opened(s.owner, t2, 1)
    s.cache.flush()
    assertEquals(0L, rows(s.temp.paths.cache, t1), "the pending deletion commits with the next write")
    assertEquals(CacheEvent.Durable(CacheKey(s.owner, CacheResource.Thread(t1)), 2), s.events.last())
    s.storage.close()
  }

  @Test
  fun aDeletionThatNeverCommittedStaysGoneAfterARestart() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 100))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.flush()
    s.storage.close()
    val reopened = s.temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertNull(reopened.cache.resumeBase(s.owner, t1), "a deleted thread must not come back after a restart")
    assertNull(reopened.cache.paint(s.owner, t1))
    reopened.close()
  }

  @Test
  fun aListDeletionThatFailedReadsAsGoneIsRetriedAndStaysGoneAfterARestart() = runTest {
    val s = opened()
    s.cache.submit(CacheChange.Shell(s.owner, 1, bytes(7), bytes(1, 2)))
    s.cache.flush()
    withConnection(s.temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON shell_cache BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    s.cache.submit(CacheChange.ShellGone(s.owner, 2))
    s.cache.flush()
    assertTrue(s.events.any { it is CacheEvent.WriteFailed })
    assertNull(s.cache.shell(s.owner), "a list whose deletion failed must not read again")
    s.cache.submit(CacheChange.Shell(s.owner, 1, bytes(7), bytes(1, 2)))
    s.cache.flush()
    assertNull(s.cache.shell(s.owner), "older output stays fenced")
    s.storage.close()
    val reopened = s.temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertNull(reopened.cache.shell(s.owner), "a refused list must not paint again after a restart")
    reopened.close()
  }

  @Test
  fun oneEvictionStaysWithinTheResumeWriteBudget() = runTest {
    val s = opened(CacheBudget(maxBytes = Long.MAX_VALUE, maxThreads = 1))
    s.cache.submit(base(s.owner, t1, 1, 1))
    s.cache.flush()
    val before = s.driver.writes
    s.cache.submit(base(s.owner, t2, 1, 1))
    s.cache.flush()
    assertNull(s.cache.manifest(s.owner, t1))
    assertTrue(s.cache.manifest(s.owner, t2) != null)
    val writes = s.driver.writes - before
    assertTrue(writes <= 5, "a base that evicts one thread wrote $writes statements")
    s.storage.close()
  }

  @Test
  fun aFlushAfterTheOwningScopeEndsFailsInsteadOfHanging() = runTest {
    val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
    val storage = TempStorage().open(scope, StandardTestDispatcher(testScheduler))
    scope.cancel()
    val failure = runCatching { withTimeout(1_000) { storage.cache.flush() } }.exceptionOrNull()
    assertTrue(failure != null && failure !is TimeoutCancellationException, "flush ended with $failure")
  }

  @Test
  fun aWriterErrorNeverCancelsTheCallersOtherWork() = runTest {
    val handled = ArrayList<Throwable>()
    val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, failure -> handled += failure })
    val sibling = scope.launch { awaitCancellation() }
    val s = opened(scope = scope)
    s.driver.failNextWrite = AssertionError("writer bug")
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1))
    assertEquals("writer bug", runCatching { withTimeout(10_000) { s.cache.flush() } }.exceptionOrNull()?.message)
    assertTrue(sibling.isActive, "the cache writer failing must not cancel unrelated work in the caller's scope")
    assertEquals(listOf("writer bug"), handled.map { it.message })
    sibling.cancel()
  }

  private fun submitLargeBase(s: Opened): WeakReference<Blob> {
    val resume = sized(1_048_576, 5)
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 1, resume = resume))
    return WeakReference(resume)
  }

  @Test
  fun aWriteFailureNeverKeepsTheFailedDataAlive() = runTest {
    val s = opened()
    s.cache.opened(s.owner, t2, 1)
    s.cache.flush()
    s.driver.failNextWrite = IllegalStateException("disk says no")
    val resume = submitLargeBase(s)
    s.cache.flush()
    val failed = s.events.filterIsInstance<CacheEvent.WriteFailed>().single()
    repeat(3) { System.gc() }
    assertNull(resume.get(), "the failure event still reaches the 1 MB resume blob")
    assertEquals(setOf(CacheKey(s.owner, CacheResource.Thread(t1))), failed.keys)
    s.storage.close()
  }

  @Test
  fun anUnreadEventStreamStaysBounded() = runTest {
    val s = opened(CacheBudget(maxThreads = 10_000))
    for (index in 0 until 3_000) s.cache.submit(base(s.owner, ThreadId("t$index"), 1, 1, paint = bytes(1)))
    s.cache.flush()
    val events = s.events
    assertTrue(events.size <= 1_025, "an unread stream held ${events.size} events")
    assertEquals(CacheEvent.Lagged, events.last(), "a reader that fell behind is told so after the events that were kept")
    assertEquals(CacheEvent.Durable(CacheKey(s.owner, CacheResource.Thread(ThreadId("t0"))), 1), events.first())
    s.storage.close()
  }

  @Test
  fun aDeletionAndItsReplacementInOneFailedBatchNeverBringTheDeletedCursorBack() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 100))
    s.cache.flush()
    withConnection(s.temp.paths.cache) {
      it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END")
      it.execSQL("CREATE TRIGGER no_replace BEFORE UPDATE ON thread_resume BEGIN SELECT RAISE(ABORT, 'disk says no'); END")
    }
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 2))
    s.cache.submit(base(s.owner, t1, revision = 3, seq = 300))
    s.cache.flush()
    assertTrue(s.events.any { it is CacheEvent.WriteFailed })
    assertNull(s.cache.resumeBase(s.owner, t1), "the deleted cursor is readable right after the failed batch")
    assertNull(s.cache.paint(s.owner, t1))
    withConnection(s.temp.paths.cache) {
      it.execSQL("DROP TRIGGER no_delete")
      it.execSQL("DROP TRIGGER no_replace")
    }
    s.cache.submit(CacheChange.ThreadUnresumable(s.owner, t1, 4))
    s.cache.opened(s.owner, t2, 1)
    s.cache.flush()
    assertEquals(0L, rows(s.temp.paths.cache, t1), "the deletion never committed although a later write went through")
    assertNull(s.cache.resumeBase(s.owner, t1))
    s.storage.close()
    val reopened = s.temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertNull(reopened.cache.resumeBase(s.owner, t1), "the deleted cursor came back after a restart")
    assertNull(reopened.cache.paint(s.owner, t1))
    reopened.close()
  }

  private class RefusingDriver(private val delegate: SQLiteDriver = BundledSQLiteDriver()) : SQLiteDriver {
    var armed = false
    var refusals = 0

    override fun open(fileName: String): SQLiteConnection {
      if (armed && File(fileName).name == "cache.db" && refusals-- > 0) throw IllegalStateException("cannot open the cache")
      return delegate.open(fileName)
    }
  }

  private suspend fun TestScope.deletionWithNoWriter(refusals: Int) {
    val first = opened()
    first.cache.submit(base(first.owner, t1, revision = 1, seq = 100))
    first.cache.flush()
    first.storage.close()
    val driver = RefusingDriver()
    val second = first.temp.open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver)
    val events = CacheEvents(second)
    assertEquals(100L, second.cache.resumeBase(first.owner, t1)?.seq)
    driver.refusals = refusals
    driver.armed = true
    second.cache.submit(CacheChange.ThreadDeleted(first.owner, t1, 2))
    second.cache.flush()
    assertTrue(events.all.any { it is CacheEvent.WriteFailed }, "the failed open went unreported")
    assertNull(second.cache.resumeBase(first.owner, t1))
    second.close()
    driver.armed = false
    val third = first.temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertNull(third.cache.resumeBase(first.owner, t1), "the deleted cursor came back after a restart")
    assertNull(third.cache.paint(first.owner, t1))
    assertNull(third.cache.manifest(first.owner, t1))
    third.close()
  }

  @Test fun aDeletionWhoseWriterFailedToOpenOnceIsFinishedByTheTimeTheStoreCloses() = runTest { deletionWithNoWriter(refusals = 1) }

  @Test fun aDeletionWhoseWriterNeverOpenedStillStaysGoneAfterARestart() = runTest { deletionWithNoWriter(refusals = Int.MAX_VALUE) }

  @Test
  fun theFenceAgainstLateWritesHoldsForThreadsWhoseOwnFenceWasFoldedAway() = runTest {
    val s = opened(CacheBudget(maxThreads = 10_000))
    val count = 2_500
    for (index in 1..count) s.cache.submit(base(s.owner, ThreadId("k$index"), revision = index.toLong(), seq = index.toLong()))
    s.cache.flush()
    s.cache.submit(base(s.owner, ThreadId("k1"), revision = 1, seq = 999))
    s.cache.submit(base(s.owner, ThreadId("fresh"), revision = 2, seq = 999))
    s.cache.flush()
    assertEquals(1L, s.cache.resumeBase(s.owner, ThreadId("k1"))?.seq, "a late write overwrote a newer base")
    assertNull(s.cache.resumeBase(s.owner, ThreadId("fresh")), "a write older than the folded fences was taken")
    s.cache.submit(base(s.owner, ThreadId("k1"), revision = count + 1L, seq = 5_000))
    s.cache.flush()
    assertEquals(5_000L, s.cache.resumeBase(s.owner, ThreadId("k1"))?.seq)
    s.storage.close()
  }

  @Test
  fun largeSnapshotsCompressOnDiskAndUnchangedRowsSkipWritesAcrossColdReopen() = runTest {
    val s = opened()
    val payload = Blob.adopt(("{\"pulls\":[" + (1..200).joinToString(",") { "{\"id\":$it,\"title\":\"PR $it\"}" } + "]}").encodeToByteArray())
    val shellBasis = bytes(1, 2, 3, 4)
    val shellState = sized(4_096, 42)
    s.cache.save(s.owner, SnapshotKind.OpenPulls, payload)
    s.cache.save(s.owner, SnapshotKind.Usage, payload)
    s.cache.submit(CacheChange.Shell(s.owner, 1, shellBasis, shellState))
    s.cache.flush()
    assertEquals(payload, s.cache.snapshot(s.owner, SnapshotKind.OpenPulls))
    assertEquals(payload, s.cache.snapshot(s.owner, SnapshotKind.Usage))
    var storedBytes = 0L
    withConnection(s.temp.paths.cache) { conn ->
      conn.prepare("SELECT length(data) FROM host_snapshot WHERE kind = 'OpenPulls'").use { stmt ->
        assertTrue(stmt.step())
        storedBytes = stmt.getLong(0)
      }
    }
    assertTrue(storedBytes < payload.size / 2L, "expected compressed snapshot < ${payload.size / 2}, was $storedBytes")
    s.storage.close()

    val driver2 = CountingDriver()
    val reopened = s.temp.open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver2)
    val beforeWrites = driver2.stepped.count { it.first == "cache.db" && (it.second.startsWith("INSERT OR REPLACE INTO host_snapshot") || it.second.startsWith("INSERT INTO shell_cache")) }
    reopened.cache.save(s.owner, SnapshotKind.OpenPulls, payload)
    reopened.cache.save(s.owner, SnapshotKind.Usage, payload)
    reopened.cache.submit(CacheChange.Shell(s.owner, 1, shellBasis, shellState))
    reopened.cache.flush()
    val afterWrites = driver2.stepped.count { it.first == "cache.db" && (it.second.startsWith("INSERT OR REPLACE INTO host_snapshot") || it.second.startsWith("INSERT INTO shell_cache")) }
    assertEquals(beforeWrites, afterWrites)
    assertEquals(payload, reopened.cache.snapshot(s.owner, SnapshotKind.OpenPulls))
    assertEquals(shellState, reopened.cache.shell(s.owner)?.state)
    reopened.close()
  }
}
