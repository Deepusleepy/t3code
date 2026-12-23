package dev.deepu.fast.app.data

import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.StoragePaths
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [34])
class AndroidDatabaseTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun aThreadLargerThanARowWindowReadsBackWholeOnAndroidsOwnDatabase() = runBlocking {
    val storage = open(this)
    val owner = storage.register(EnvironmentId("e1"), "Host", "https://host.example", "{}", "secret", 1).owner
    val large = Blob.adopt(ByteArray(5 * 1024 * 1024 + 3) { (it * 31).toByte() })
    storage.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(7)), 40, large, large))
    storage.cache.flush()
    assertEquals(large, storage.cache.resumeBase(owner, thread)?.resume)
    storage.close()
  }

  @Test
  fun aStoredThreadOpensWhileAnotherIsBeingSavedAfterARestart() = runBlocking {
    val small = Blob.adopt(byteArrayOf(1, 2, 3))
    val first = open(this)
    val owner = first.register(EnvironmentId("e1"), "Host", "https://host.example", "{}", "secret", 1).owner
    first.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(7)), 40, small, small))
    first.cache.flush()
    first.close()

    val storage = open(this)
    storage.cache.submit(CacheChange.ThreadBase(owner, ThreadId("t2"), 1, Blob.adopt(byteArrayOf(7)), 40, small, small))
    storage.cache.flush()
    val saving = AndroidSQLiteDriver().open(cachePath)
    saving.execSQL("BEGIN EXCLUSIVE")
    saving.execSQL("UPDATE thread_resume SET resume = x'00'")
    val read = async { storage.cache.resumeBase(owner, thread)?.resume }
    val opened = withTimeoutOrNull(2_000) { read.await() }
    saving.execSQL("ROLLBACK")
    read.join()
    saving.close()
    assertEquals(small, opened)
    storage.close()
  }

  @Test
  fun aPastedTextLargerThanARowWindowNeverStopsTheAppFromStarting() = runBlocking {
    open(this).close()
    val pasted = "printf('%.*c', 5000000, 'a')"
    val stored = AndroidSQLiteDriver().open(userPath)
    stored.execSQL("INSERT INTO launch_drafts(id, scratch, text, thread, command, message, needs_host, tried, thrown, touched_at) VALUES ('d1', 0, $pasted, 't-1', 'c-1', 'm-1', 0, 0, 0, 1)")
    stored.execSQL("INSERT INTO drafts(env, thread, revision, text) VALUES ('e1', 't1', 1, $pasted)")
    stored.close()

    val storage = open(this)
    assertTrue(checkNotNull(storage.user.draft(EnvironmentId("e1"), thread)?.text).length > CommandWire.MAX_TEXT_CHARS)
    storage.close()
  }

  private val thread = ThreadId("t1")
  private val userPath
    get() = File(folder.root, "user.db").path
  private val cachePath
    get() = File(folder.root, "cache.db").path

  private suspend fun open(scope: CoroutineScope) =
    Storage.open(
      AndroidSQLiteDriver(), StoragePaths(userPath, cachePath), { path -> File(path).delete() }, InMemoryVault(),
      StorageDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.IO), scope, { "credential" },
    )
}
