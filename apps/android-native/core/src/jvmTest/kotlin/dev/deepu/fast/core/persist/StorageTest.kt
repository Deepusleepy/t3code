package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class StorageTest {
  private val env = EnvironmentId("e1")
  private val thread = ThreadId("t1")

  @Test
  fun repairSwitchesToTheNewSecretAndDeletesTheOldOne() = runTest {
    val vault = MemoryVault()
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    val first = storage.pair("e1", secret = "old")
    val second = storage.pair("e1", secret = "new")
    assertEquals(mapOf(second.credential to "new"), vault.secrets)
    assertEquals(listOf(first.credential), vault.deleted)
    assertEquals(second, storage.user.registration(env))
    storage.close()
  }

  @Test
  fun aSecretStagedBeforeACrashIsDeletedOnNextOpen() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val storage = temp.open(backgroundScope, dispatcher, vault)
    val kept = storage.pair("e1", secret = "kept")
    val abandoned = CredentialRef("cred-crashed")
    storage.user.stageCredential(abandoned)
    vault.write(abandoned, "half-paired")
    storage.close()
    val reopened = temp.open(backgroundScope, dispatcher, vault)
    assertEquals(mapOf(kept.credential to "kept"), vault.secrets)
    assertEquals(kept, reopened.user.registration(env))
    reopened.close()
  }

  @Test
  fun forgettingAHostRemovesItsDraftsOutboxCacheAndSecret() = runTest {
    val vault = MemoryVault()
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    val owner = storage.pair("e1").owner
    storage.pair("e2")
    storage.user.saveDraft(env, thread, 1, "draft")
    storage.user.submit(NewSubmission(OperationId("op"), env, owner.gen, thread, "m", "text", 2, "c", "{}", 1))
    storage.cache.submit(CacheChange.ThreadPaint(owner, thread, 1, Blob.adopt(byteArrayOf(1))))
    storage.cache.flush()
    storage.forgetHost(env)
    assertNull(storage.user.registration(env))
    assertNull(storage.user.draft(env, thread))
    assertEquals(emptyList(), storage.user.operations(env))
    assertNull(storage.cache.paint(owner, thread))
    assertEquals(1, vault.secrets.size)
    storage.cache.submit(CacheChange.ThreadPaint(owner, thread, 2, Blob.adopt(byteArrayOf(2))))
    storage.cache.flush()
    assertNull(storage.cache.paint(owner, thread), "a late write from the forgotten grant stays out")
    storage.close()
  }

  @Test
  fun repairingTheCacheEmptiesItAndKeepsUserData() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val owner = storage.pair("e1").owner
    storage.user.saveDraft(env, thread, 1, "draft")
    storage.cache.submit(CacheChange.ThreadPaint(owner, thread, 1, Blob.adopt(byteArrayOf(1))))
    storage.cache.flush()
    storage.repairCache()
    assertNull(storage.cache.paint(owner, thread))
    assertEquals("draft", storage.user.draft(env, thread)?.text)
    storage.cache.submit(CacheChange.ThreadPaint(owner, thread, 1, Blob.adopt(byteArrayOf(3))))
    storage.cache.flush()
    assertEquals(Blob.adopt(byteArrayOf(3)), storage.cache.paint(owner, thread))
    storage.close()
  }

  @Test
  fun aBrokenOrOutdatedCacheFileIsReplacedOnOpen() = runTest {
    for (contents in listOf("not a database at all".toByteArray(), null)) {
      val temp = TempStorage()
      if (contents != null) File(temp.paths.cache).writeBytes(contents)
      else
        BundledSQLiteDriver().open(temp.paths.cache).apply {
          prepare("PRAGMA user_version=7").use { it.step() }
          close()
        }
      val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
      val owner = storage.pair("e1").owner
      storage.cache.submit(CacheChange.ThreadPaint(owner, thread, 1, Blob.adopt(byteArrayOf(9))))
      storage.cache.flush()
      assertNotNull(storage.cache.paint(owner, thread))
      storage.close()
    }
  }

  @Test
  fun fullResetDeletesEverySecretAndBothDatabases() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    storage.pair("e1")
    storage.pair("e2")
    storage.fullReset()
    assertTrue(vault.secrets.isEmpty())
    assertFalse(File(temp.paths.user).exists())
    assertFalse(File(temp.paths.cache).exists())
  }

  @Test
  fun forgettingAHostWhoseCacheCannotBeClearedSaysSoAndFinishesAtTheNextOpen() = runTest {
    val temp = TempStorage()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val storage = temp.open(backgroundScope, dispatcher)
    val owner = storage.pair("e1").owner
    storage.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(7)), 100, Blob.adopt(byteArrayOf(1)), Blob.adopt(byteArrayOf(2))))
    storage.cache.flush()
    withConnection(temp.paths.cache) { it.execSQL("CREATE TRIGGER no_delete BEFORE DELETE ON thread_paint BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    assertTrue(runCatching { storage.forgetHost(env) }.isFailure, "a forget whose cache rows stayed on disk must not report success")
    assertNull(storage.user.registration(env))
    assertNull(storage.cache.resumeBase(owner, thread))
    storage.close()
    withConnection(temp.paths.cache) { it.execSQL("DROP TRIGGER no_delete") }
    val reopened = temp.open(backgroundScope, dispatcher)
    assertNull(reopened.cache.resumeBase(owner, thread), "the forgotten grant's cache must not come back")
    reopened.cache.flush()
    var left = -1L
    withConnection(temp.paths.cache) { connection -> connection.prepare("SELECT (SELECT COUNT(*) FROM thread_paint) + (SELECT COUNT(*) FROM thread_resume) + (SELECT COUNT(*) FROM thread_meta)").use { it.step(); left = it.getLong(0) } }
    assertEquals(0L, left, "the next open finishes the forget")
    reopened.close()
  }
}
