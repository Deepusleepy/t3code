package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.CacheEvent
import dev.deepu.fast.core.persist.CacheKey
import dev.deepu.fast.core.persist.CacheResource
import dev.deepu.fast.core.persist.ThreadManifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The in-memory answer to "where may this thread resume from", kept true by the store's events alone. */
class CacheMirrorTest {
  private val owner = Owner(EnvironmentId("e1"), 2)
  private val earlier = Owner(EnvironmentId("e1"), 1)
  private val a = ThreadId("a")
  private val b = ThreadId("b")

  private fun key(thread: ThreadId, of: Owner = owner) = CacheKey(of, CacheResource.Thread(thread))

  private fun blob() = Blob.adopt(ByteArray(1))

  private fun base(thread: ThreadId, revision: Long, seq: Long) = CacheChange.ThreadBase(owner, thread, revision, blob(), seq, blob(), blob())

  private fun loaded(vararg stored: Pair<ThreadId, Long?>): CacheMirror =
    CacheMirror(owner).also { mirror -> mirror.load(stored.associate { (thread, seq) -> thread to ThreadManifest(seq, 10, null) }) }

  @Test
  fun itKnowsNothingUntilTheManifestsAreReadAndThenOnlyTheThreadsThatHoldABase() {
    val mirror = CacheMirror(owner)
    assertFalse(mirror.isLoaded)
    mirror.load(mapOf(a to ThreadManifest(60, 10, null), b to ThreadManifest(null, 10, null)))
    assertTrue(mirror.isLoaded)
    assertEquals(Seq(60), mirror.durable(a))
    assertEquals(Seq.None, mirror.durable(b))
  }

  @Test
  fun aCursorCountsOnlyOnceTheStoreSaysThatExactWriteIsOnDisk() {
    val mirror = loaded(a to 60)
    mirror.submitted(base(a, 5, 70), Seq(70))
    mirror.submitted(base(a, 6, 80), Seq(80))
    assertEquals(Seq(60), mirror.durable(a))
    mirror.event(CacheEvent.Durable(key(a), 5))
    assertEquals(Seq(70), mirror.durable(a))
    mirror.event(CacheEvent.Durable(key(a), 6))
    assertEquals(Seq(80), mirror.durable(a))
    mirror.event(CacheEvent.Durable(key(a), 9))
    assertEquals(Seq(80), mirror.durable(a))
  }

  @Test
  fun aPaintWriteMovesNoCursorAndADeletionRemovesIt() {
    val mirror = loaded(a to 60)
    mirror.submitted(CacheChange.ThreadPaint(owner, a, 5, blob()), Seq(60))
    mirror.event(CacheEvent.Durable(key(a), 5))
    assertEquals(Seq(60), mirror.durable(a))
    mirror.submitted(CacheChange.ThreadDeleted(owner, a, 6), Seq.None)
    assertEquals(Seq(60), mirror.durable(a))
    mirror.event(CacheEvent.Durable(key(a), 6))
    assertEquals(Seq.None, mirror.durable(a))
  }

  @Test
  fun aFailedWriteNamesTheThreadsWhoseNewestStateIsNotOnDiskAndKeepsTheirOldCursor() {
    val mirror = loaded(a to 60, b to 40)
    mirror.submitted(base(a, 5, 70), Seq(70))
    val failed = mirror.event(CacheEvent.WriteFailed(setOf(key(a), key(b)), emptySet(), IllegalStateException("disk full")))
    assertEquals(listOf(a), failed)
    assertEquals(Seq(60), mirror.durable(a))
    mirror.event(CacheEvent.Durable(key(a), 5))
    assertEquals(Seq(60), mirror.durable(a))
  }

  @Test
  fun whatTheStoreDropsOrCannotReadIsNoLongerABase() {
    val mirror = loaded(a to 60, b to 40, ThreadId("c") to 20)
    mirror.event(CacheEvent.Evicted(key(a)))
    mirror.event(CacheEvent.Unreadable(key(b), BlobFormatException("damaged")))
    mirror.event(CacheEvent.DeletionUnrecorded(setOf(key(ThreadId("c"))), IllegalStateException("disk full")))
    assertEquals(listOf(Seq.None, Seq.None, Seq.None), listOf(a, b, ThreadId("c")).map(mirror::durable))
  }

  @Test
  fun eventsOfAnEarlierGrantOfTheSameHostChangeNothing() {
    val mirror = loaded(a to 60)
    mirror.submitted(base(a, 5, 70), Seq(70))
    mirror.event(CacheEvent.Evicted(key(a, earlier)))
    mirror.event(CacheEvent.Durable(key(a, earlier), 5))
    assertEquals(Seq(60), mirror.durable(a))
    assertTrue(mirror.event(CacheEvent.WriteFailed(setOf(key(a, earlier)), emptySet(), IllegalStateException("disk full"))).isEmpty())
  }

  @Test
  fun aRescanReplacesWhatWasKnownAndKeepsTheWritesStillOnTheirWay() {
    val mirror = loaded(a to 60, b to 40)
    mirror.submitted(base(a, 5, 70), Seq(70))
    mirror.load(mapOf(a to ThreadManifest(60, 10, null)))
    assertEquals(Seq.None, mirror.durable(b))
    mirror.event(CacheEvent.Durable(key(a), 5))
    assertEquals(Seq(70), mirror.durable(a))
  }
}
