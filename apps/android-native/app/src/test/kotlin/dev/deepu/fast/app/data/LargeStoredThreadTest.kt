package dev.deepu.fast.app.data

import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.StoragePaths
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
class LargeStoredThreadTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun aThreadLargerThanARowWindowReadsBackWholeOnAndroidsOwnDatabase() = runBlocking {
    val files = DatabaseFiles { path -> File(path).delete() }
    val storage =
      Storage.open(
        AndroidSQLiteDriver(), StoragePaths(File(folder.root, "user.db").path, File(folder.root, "cache.db").path), files, InMemoryVault(),
        StorageDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.IO), this, { "credential" },
      )
    val owner = storage.register(EnvironmentId("e1"), "Host", "https://host.example", "{}", "secret", 1).owner
    val thread = ThreadId("t1")
    val large = Blob.adopt(ByteArray(5 * 1024 * 1024 + 3) { (it * 31).toByte() })
    storage.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(7)), 40, large, large))
    storage.cache.flush()
    assertEquals(large, storage.cache.resumeBase(owner, thread)?.resume)
    storage.close()
  }
}
