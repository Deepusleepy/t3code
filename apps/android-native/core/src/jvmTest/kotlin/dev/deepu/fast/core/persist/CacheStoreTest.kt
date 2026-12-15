package dev.deepu.fast.core.persist

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class CacheStoreTest {
  private val t1 = ThreadId("t1")
  private val t2 = ThreadId("t2")
  private val t3 = ThreadId("t3")

  private fun bytes(vararg values: Int) = Blob.adopt(ByteArray(values.size) { values[it].toByte() })

  private fun sized(size: Int, fill: Int) = Blob.adopt(ByteArray(size) { fill.toByte() })

  private class Opened(val storage: Storage, val owner: Owner, val events: MutableList<CacheEvent>, val driver: CountingDriver) {
    val cache get() = storage.cache
  }

  private suspend fun TestScope.opened(budget: CacheBudget = CacheBudget(), scope: CoroutineScope = backgroundScope): Opened {
    val events = ArrayList<CacheEvent>()
    val driver = CountingDriver()
    val storage = TempStorage().open(scope, StandardTestDispatcher(testScheduler), driver = driver, budget = budget, events = events)
    return Opened(storage, storage.pair("e1").owner, events, driver)
  }

  private fun base(owner: Owner, thread: ThreadId, revision: Long, seq: Long, paint: Blob = bytes(revision.toInt()), resume: Blob = bytes(revision.toInt(), 0)) =
    CacheChange.ThreadBase(owner, thread, revision, bytes(7), seq, paint, resume)

  @Test
  fun aPaintUpdateKeepsThePreviousCompleteBaseAndItsCursor() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 40, resume = bytes(4, 0)))
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 2, bytes(5, 5)))
    s.cache.flush()
    val resume = s.cache.resumeBase(s.owner, t1)!!
    assertEquals(40, resume.seq)
    assertEquals(bytes(4, 0), resume.resume)
    assertEquals(bytes(5, 5), s.cache.paint(s.owner, t1))
    s.storage.close()
  }

  @Test
  fun theWriterAcknowledgesExactlyTheRevisionItCommitted() = runTest {
    val s = opened()
    val key = CacheKey(s.owner, CacheResource.Thread(t1))
    s.cache.submit(base(s.owner, t1, revision = 1, seq = 10))
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 2, bytes(2)))
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 3, bytes(3)))
    s.cache.flush()
    assertEquals(listOf<CacheEvent>(CacheEvent.Durable(key, 3)), s.events)
    assertEquals(bytes(3), s.cache.paint(s.owner, t1))
    s.storage.close()
  }

  @Test
  fun aDeletionFencesALateOlderCommit() = runTest {
    val s = opened()
    s.cache.submit(base(s.owner, t1, revision = 5, seq = 10))
    s.cache.flush()
    s.cache.submit(CacheChange.ThreadDeleted(s.owner, t1, 6))
    s.cache.submit(base(s.owner, t1, revision = 4, seq = 9))
    s.cache.flush()
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 5, bytes(1)))
    s.cache.flush()
    assertNull(s.cache.paint(s.owner, t1))
    assertNull(s.cache.manifest(s.owner, t1))
    s.storage.close()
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
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 2, bytes(9)))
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
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 1, v1.encode("old layout")))
    s.cache.flush()
    assertEquals("old layout", s.cache.paint(s.owner, t1, v1))
    assertNull(s.cache.paint(s.owner, t1, v2))
    assertTrue(s.events.any { it is CacheEvent.Unreadable && it.key == CacheKey(s.owner, CacheResource.Thread(t1)) })
    s.storage.close()
  }

  @Test
  fun decodingRunsThroughTheCodecTheModelSupplies() = runTest {
    val s = opened()
    val codec =
      object : BlobCodec<String> {
        override fun encode(value: String) = Blob.adopt(value.encodeToByteArray())

        override fun decode(blob: Blob) = blob.toByteArray().decodeToString()
      }
    s.cache.submit(CacheChange.ThreadPaint(s.owner, t1, 1, codec.encode("painted")))
    s.cache.flush()
    assertEquals("painted", s.cache.paint(s.owner, t1, codec))
    assertNull(s.cache.paint(Owner(EnvironmentId("e1"), s.owner.gen + 1), t1, codec))
    s.storage.close()
  }
}
