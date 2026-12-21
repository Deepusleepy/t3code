package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
  fun aSecretStagedBeforeACrashIsDeletedAfterTheNextOpen() = runTest {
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
    reopened.releaseAbandoned()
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
    storage.user.saveDraft(held(owner), thread, 1, "draft")
    storage.user.submit(NewSubmission(OperationId("op"), held(owner), thread, "m", "text", 2, "c", "{}", 1))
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
    storage.user.saveDraft(held(owner), thread, 1, "draft")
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
  fun forgettingAHostGivesItsCacheDiskSpaceBack() = runTest {
    val temp = TempStorage()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    val owner = storage.pair("e1").owner
    val big = ByteArray(1 shl 20) { (it * 31 + it / 7).toByte() }
    for (index in 0 until 8) storage.cache.submit(CacheChange.ThreadBase(owner, ThreadId("t$index"), index + 1L, Blob.adopt(byteArrayOf(0)), 1, Blob.adopt(byteArrayOf(1)), Blob.adopt(big.copyOf())))
    storage.cache.flush()
    storage.forgetHost(env)
    storage.cache.submit(CacheChange.ThreadPaint(storage.pair("e2").owner, thread, 100, Blob.adopt(byteArrayOf(2))))
    storage.cache.flush()
    val kept = listOf("", "-wal").sumOf { File(temp.paths.cache + it).length() }
    assertTrue(kept < 2L * (1 shl 20), "cache.db and its WAL still hold $kept bytes after an 8 MB host was forgotten")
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
  fun cleanupRunningDuringAnImportOrAPairingNeverDeletesTheNewSecret() = runTest {
    for (during in listOf("pairing", "import")) {
      val temp = TempStorage()
      val vault = MemoryVault()
      val dispatcher = StandardTestDispatcher(testScheduler)
      val crashed = CredentialRef("cred-crashed")
      val first = temp.open(backgroundScope, dispatcher, vault)
      first.user.stageCredential(crashed)
      vault.write(crashed, "half-paired")
      first.close()
      if (during == "import") OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://e1.example", 11) }
      val storage = temp.open(backgroundScope, dispatcher, vault)
      vault.holdAfterWrite = CompletableDeferred()
      val credential = Credential(env, "https://e1.example", "token", TokenBinding.Bearer, emptyList(), 9_000_000_000_000)
      val switching =
        async {
          if (during == "pairing") storage.pair("e1", secret = "new")
          else storage.importLegacy({ File(it).exists() }, MemoryLegacySecrets(mapOf(env to credential)))
        }
      testScheduler.runCurrent()
      val cleanup = async { storage.releaseAbandoned() }
      testScheduler.runCurrent()
      assertTrue(cleanup.isCompleted, "$during: cleanup waits on no lock while the vault is slow")
      assertEquals(listOf(crashed), vault.deleted, during)
      vault.holdAfterWrite!!.complete(Unit)
      switching.await()
      val registration = assertNotNull(storage.user.registration(env), during)
      assertNotNull(vault.read(registration.credential), "$during: the new secret is still there")
      storage.close()
    }
  }

  @Test
  fun aWipeLeavesNoDatabaseNoSecretAndNoLegacyFile() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    storage.pair("e1")
    storage.close()
    OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://desk", 11) }
    val legacy = MemoryLegacySecrets()
    Storage.wipe(BundledSQLiteDriver(), temp.paths, JvmDatabaseFiles, { File(it).exists() }, vault, legacy, onError = { throw it })
    assertTrue(vault.secrets.isEmpty())
    for (path in listOf(temp.paths.user, temp.paths.cache, temp.paths.legacy)) assertFalse(File(path).exists(), path)
    assertTrue(legacy.discarded)
  }

  @Test
  fun fullResetDeletesEverySecretAndBothDatabases() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    storage.pair("e1")
    storage.pair("e2")
    storage.fullReset({ File(it).exists() }, null, onError = { throw it })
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

  @Test
  fun pairingAgainOrForgettingStopsWhoeverHoldsTheOldGrantBeforeTheSwitch() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val first = storage.pair("e1").owner
    val other = storage.pair("e2").owner
    val held = storage.hold(first)
    val elsewhere = storage.hold(other)
    val registeredAtStop = ArrayList<Owner?>()
    held.onRevoked { registeredAtStop += storage.user.registration(env)?.owner }
    elsewhere.onRevoked { error("another environment's grant was stopped") }
    assertTrue(held.isCurrent)
    val second = storage.pair("e1").owner
    assertFalse(held.isCurrent)
    assertEquals(listOf<Owner?>(first), registeredAtStop, "the old grant's holder finished stopping before the new registration existed")
    assertTrue(elsewhere.isCurrent)

    val stale = storage.hold(first)
    var stoppedAtOnce = 0
    stale.onRevoked { stoppedAtOnce++ }
    assertFalse(stale.isCurrent, "a grant the environment no longer has is handed out revoked")
    assertEquals(1, stoppedAtOnce)

    val current = storage.hold(second)
    var stops = 0
    current.onRevoked { stops++ }
    storage.forgetHost(env)
    assertFalse(current.isCurrent)
    assertEquals(1, stops)

    val released = storage.hold(storage.pair("e1").owner)
    released.onRevoked { error("a released hold was stopped") }
    released.release()
    storage.pair("e1")
    assertEquals(1, stops, "a stop runs once")
    storage.close()
  }
}
