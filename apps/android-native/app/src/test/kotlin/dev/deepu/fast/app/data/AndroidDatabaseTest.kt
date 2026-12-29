package dev.deepu.fast.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
class AndroidDatabaseTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun aThreadLargerThanARowWindowReadsBackWholeEvenWhileItIsReplacedBetweenItsParts() = runBlocking {
    val before = pattern(seed = 1)
    val after = pattern(seed = 2)
    var betweenParts = {}
    val storage = open(this, betweenParts = { betweenParts() })
    val owner = storage.register(env, "Host", "https://host.example", "{}", "secret", 1).owner
    suspend fun store(seq: Long, thread: Blob) {
      storage.cache.submit(CacheChange.ThreadBase(owner, this@AndroidDatabaseTest.thread, seq, Blob.adopt(byteArrayOf(7)), seq, thread, thread))
      storage.cache.flush()
    }
    store(1, before)
    betweenParts = {
      betweenParts = {}
      runBlocking { store(2, after) }
    }
    val read = checkNotNull(storage.cache.resumeBase(owner, thread))
    assertEquals(1, read.seq)
    assertEquals(before, read.resume)
    assertEquals(after, storage.cache.resumeBase(owner, thread)?.resume)
    storage.close()
  }

  @Test
  fun aStoredThreadOpensWhileAnotherIsBeingSavedAfterARestart() = runBlocking {
    val small = Blob.adopt(byteArrayOf(1, 2, 3))
    val first = open(this)
    val owner = first.register(env, "Host", "https://host.example", "{}", "secret", 1).owner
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
  fun nothingLargerThanARowWindowStopsTheAppFromStartingOrIsLost() = runBlocking {
    val first = open(this)
    val owner = first.register(env, "Host", "https://host.example", "{}", "secret", 1).owner
    val long = "é".repeat(3_000_000)
    val payload = CommandWire.message(MessageCommand(thread, long, emptyList(), SendMode.Auto), "c1", "m1")
    val shown = "zeroblob(3000000)"
    first.close()
    AndroidSQLiteDriver().open(userPath).use { stored ->
      stored.prepare("UPDATE registrations SET facts = ?1, config_cache = ?1").use { it.bindText(1, long); it.step() }
      stored.prepare("INSERT INTO launch_drafts(id, scratch, text, thread, command, message, sent, needs_host, tried, thrown, touched_at) VALUES ('d1', 0, ?1, 't-1', 'c-1', 'm-1', ?1, 0, 0, 0, 1)").use { it.bindText(1, long); it.step() }
      stored.prepare("INSERT INTO drafts(env, thread, revision, text) VALUES ('e1', 't1', 1, ?1)").use { it.bindText(1, long); it.step() }
      stored.prepare("INSERT INTO outbox(op, env, thread, gen, message_id, text, command_id, payload, status, attempts, created_at) VALUES ('o1', 'e1', 't1', ${owner.gen}, 'm1', ?1, 'c1', ?2, 'Pending', 0, 5)").use { it.bindText(1, long); it.bindText(2, payload); it.step() }
      stored.execSQL("INSERT INTO outbox(op, env, thread, gen, command_id, payload, status, attempts, created_at, control, shown) VALUES ('o2', 'e1', 't1', ${owner.gen}, 'c2', '{}', 'Pending', 0, 5, 1, $shown)")
      stored.execSQL("INSERT INTO kept_actions(id, env, action) VALUES ('a1', 'e1', $shown)")
    }

    val storage = open(this)
    assertEquals(long, storage.user.draft(env, thread)?.text)
    assertEquals(long, storage.user.facts(env))
    val (message, answer) = storage.user.operations(env)
    assertEquals(listOf(payload, long), listOf(message.payload, (message.kind as OperationKind.Message).text))
    assertEquals(3_000_000, answer.shown?.size)
    storage.close()
  }

  @Test
  fun theNewThreadComposerReopensTheEntireDraftBeyondTheAndroidRowWindow() = runBlocking {
    open(this).close()
    val drafts = mapOf("short" to "note", "large" to "é".repeat(1_200_000) + "end")
    AndroidSQLiteDriver().open(userPath).use { db ->
      for ((id, text) in drafts) {
        db.prepare("INSERT INTO launch_drafts(id, scratch, text, thread, command, message, needs_host, tried, thrown, touched_at) VALUES (?1, 0, ?2, ?1, ?1, ?1, 0, 0, 0, 1)").use {
          it.bindText(1, id)
          it.bindText(2, text)
          it.step()
        }
      }
    }
    val scope = coreScope()
    val sockets = fakeSocketThread()
    try {
      val host = FakeHost(sockets)
      val core = T3Core(corePlatform(folder.root, InMemoryVault(), host, host, scope, { "test" }))
      core.startInFront()
      for ((id, expected) in drafts) {
        val composer = core.newThread(id)
        try {
          val restored = composer.model.value.text
          assertEquals(expected.length, restored.length)
          assertEquals(expected, restored)
        } finally {
          composer.close()
        }
      }
    } finally {
      scope.cancel()
      sockets.cancel()
    }
  }

  private val env = EnvironmentId("e1")
  private val thread = ThreadId("t1")
  private val userPath
    get() = File(folder.root, "user.db").path
  private val cachePath
    get() = File(folder.root, "cache.db").path

  private fun pattern(seed: Int) = Blob.adopt(ByteArray(5 * 1024 * 1024 + 3) { (it * 31 + (it shr 20) + seed).toByte() })

  /** Android's own driver, which calls [betweenParts] before the second part of a long cell is read. */
  private class PartsDriver(private val betweenParts: () -> Unit) : SQLiteDriver {
    override fun open(fileName: String): SQLiteConnection {
      val connection = AndroidSQLiteDriver().open(fileName)
      return object : SQLiteConnection by connection {
        override fun prepare(sql: String): SQLiteStatement {
          val statement = connection.prepare(sql)
          var parts = 0
          return if (!sql.startsWith("SELECT substr(")) statement
          else object : SQLiteStatement by statement {
            override fun step(): Boolean {
              if (++parts == 2) betweenParts()
              return statement.step()
            }
          }
        }
      }
    }
  }

  private suspend fun open(scope: CoroutineScope, betweenParts: () -> Unit = {}) =
    Storage.open(
      PartsDriver(betweenParts), StoragePaths(userPath, cachePath), { path -> File(path).delete() }, InMemoryVault(),
      StorageDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.IO), scope, { "credential" },
    )
}
