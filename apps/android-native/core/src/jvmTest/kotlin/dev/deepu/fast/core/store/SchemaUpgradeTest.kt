package dev.deepu.fast.core.store

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.commands.DISPATCH_KIND
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class SchemaUpgradeTest {
  private fun freshPath(): String {
    val dir = Files.createTempDirectory("fast-schema").toFile()
    dir.deleteOnExit()
    return File(dir, "cache.db").absolutePath
  }

  @Test
  fun freshInstallOpensWithEmptyTables() = runBlocking {
    val db = Database.open(BundledSQLiteDriver(), freshPath())
    val counts = db.read { Schema.tables.map { table -> queryOne("SELECT count(*) FROM $table") { it.getLong(0) } } }
    assertEquals(List(Schema.tables.size) { 0L }, counts)
    db.close()
  }

  @Test
  fun upgradeKeepsPairingsAndUnsentMessagesButDropsStops() = runBlocking {
    val path = freshPath()
    BundledSQLiteDriver().open(path).apply {
      execSQL("CREATE TABLE environments(id TEXT PRIMARY KEY, label TEXT NOT NULL, origin TEXT NOT NULL, descriptor TEXT NOT NULL, added_at INTEGER NOT NULL)")
      execSQL("CREATE TABLE outbox(command_id TEXT PRIMARY KEY, env TEXT NOT NULL, thread TEXT NOT NULL, kind TEXT NOT NULL, message_id TEXT, payload TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL)")
      execSQL("INSERT INTO environments VALUES ('env1', 'Studio', 'http://192.168.1.4:3773', '{}', 1)")
      execSQL("INSERT INTO outbox VALUES ('c1', 'env1', 't1', '$DISPATCH_KIND', 'm1', '{}', 'queued', 2, 0)")
      execSQL("INSERT INTO outbox VALUES ('c2', 'env1', 't1', 'thread.turn.interrupt', NULL, '{}', 'queued', 3, 0)")
      execSQL("PRAGMA user_version=1")
      close()
    }

    val db = Database.open(BundledSQLiteDriver(), path)
    val environments = db.read { query("SELECT id, label FROM environments") { it.getText(0) to it.getText(1) } }
    val commands = db.read { query("SELECT command_id FROM outbox") { it.getText(0) } }
    db.close()

    assertEquals(listOf("env1" to "Studio"), environments)
    assertEquals(listOf("c1"), commands)
  }
}
