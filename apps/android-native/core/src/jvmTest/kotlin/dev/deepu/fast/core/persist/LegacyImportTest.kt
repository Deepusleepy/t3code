package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.engine.EngineRig
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.present.SendTarget
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class LegacyImportTest {
  private val e1 = EnvironmentId("e1")
  private val e2 = EnvironmentId("e2")
  private val decision = """{"type":"runtime-request.respond","commandId":"c-decision","threadId":"t1","requestId":"q1","decision":"accept"}"""
  private val payload =
    """{"type":"message.dispatch","commandId":"c-pending","threadId":"t1","messageId":"m-pending","text":"hi","attachments":[],"dispatchMode":{"type":"start_immediately"},"deliveryIntent":"auto"}"""
  private val desk = Credential(e1, "https://desk", "token-desk", TokenBinding.Bearer, listOf("all"), 9_000_000_000_000)

  private fun message(commandId: String, thread: String = "t1", messageId: String = "m-$commandId", text: String = "hi", mode: String = """{"type":"start_immediately"}""", intent: String = ""","deliveryIntent":"auto"""") =
    """{"type":"message.dispatch","commandId":"$commandId","threadId":"$thread","messageId":"$messageId","text":"$text","attachments":[],"dispatchMode":$mode$intent}"""

  private fun exists(path: String) = File(path).exists()

  @Test
  fun aSchemaTwoAndASchemaOneDatabaseArriveQuarantinedWithTheirExactIdentityAndTheirSecrets() = runTest {
    for (schema in listOf(2, 1)) {
      val temp = TempStorage()
      OldDatabase.write(temp.paths.legacy, schema) {
        host("e1", "Desk", "https://desk", 11)
        command("c-pending", "message.dispatch", "m-pending", payload, "Uncertain", 20, 2, 21)
        command("c-rejected", "message.dispatch", "m-rejected", "{}", "Rejected", 30, 1, 31)
        command("c-done", "message.dispatch", "m-done", "{}", "Accepted", 40, 1, 41)
        command("c-stop", "run.interrupt", null, "{}", "Queued", 50, 0, null)
        command("c-decision", "runtime-request.respond", null, decision, "Uncertain", 60, 1, 61)
      }
      val vault = MemoryVault()
      val secrets = MemoryLegacySecrets(mapOf(e1 to desk))
      val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
      assertEquals(LegacyImportResult.Imported(hosts = 1, messages = 1, unverified = 2, needPairing = 0), storage.importLegacy(::exists, secrets), "schema $schema")
      val host = assertNotNull(storage.user.registration(e1))
      assertEquals("Desk" to 11L, host.label to host.addedAtMs)
      assertEquals(desk, WireJson.decodeFromString(Credential.serializer(), assertNotNull(vault.read(host.credential))), "schema $schema: the secret reads back through the new vault")
      val imported = storage.user.operations(e1)
      assertEquals(listOf("c-pending", "c-rejected", "c-decision"), imported.map { it.commandId })
      val queuedDecision = imported.last()
      assertEquals(OperationKind.ImportedControl, queuedDecision.kind)
      val firstSent = if (schema == 2) 61L else null
      assertEquals(Triple(decision, 1, firstSent), Triple(queuedDecision.payload, queuedDecision.attempts, queuedDecision.firstSentAtMs))
      val pending = imported.first()
      assertEquals(payload, pending.payload)
      assertEquals(Triple(2, if (schema == 2) 21L else null, 20L), Triple(pending.attempts, pending.firstSentAtMs, pending.createdAtMs))
      assertEquals(ThreadId("t1") to OperationKind.Message("m-pending", "hi", null, MessageShown(MessageId("m-pending"), "hi", emptyList(), SendTarget.Auto, 20L)), pending.thread to pending.kind)
      assertEquals(listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.Uncertain), imported.map { it.status }, "the old app kept no proof of a refusal, so its rejection never lets a retry use a new command id")
      assertEquals(listOf(UserStore.IMPORTED_GEN), imported.map { it.gen }.distinct())
      assertTrue(imported.all { it.gen < host.owner.gen }, "older than any grant, so held until confirmed")
      assertTrue(File(temp.paths.legacy).exists(), "schema $schema: the old database is still there")
      assertEquals(false, secrets.discarded, "schema $schema: the old credentials are still there")
      storage.close()
    }
  }

  @Test
  fun theImportRunsOnceEvenAcrossARestart() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      command("c-pending", "message.dispatch", "m-pending", payload, "Uncertain", 20, 2, 21)
      command("c-decision", "runtime-request.respond", null, decision, "Uncertain", 60, 1, 61)
    }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val vault = MemoryVault()
    val secrets = MemoryLegacySecrets(mapOf(e1 to desk))
    val first = temp.open(backgroundScope, dispatcher, vault)
    assertIs<LegacyImportResult.Imported>(first.importLegacy(::exists, secrets))
    first.user.discard(held(checkNotNull(first.user.registration(e1)).owner), OperationId("c-pending"))
    first.close()
    val second = temp.open(backgroundScope, dispatcher, vault)
    second.releaseAbandoned()
    assertEquals(LegacyImportResult.AlreadyImported, second.importLegacy(::exists, secrets))
    assertEquals(listOf("c-decision"), second.user.operations(e1).map { it.commandId })
    assertEquals(1, vault.secrets.size)
    assertEquals(listOf(e1), secrets.reads)
    second.close()
  }

  @Test
  fun aFreshInstallRecordsThatThereWasNothingToImport() = runTest {
    val temp = TempStorage()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(LegacyImportResult.NothingToImport, storage.importLegacy(::exists, null))
    OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://desk", 11) }
    assertEquals(LegacyImportResult.AlreadyImported, storage.importLegacy(::exists, null))
    storage.close()
  }

  @Test
  fun aFullResetNeverBringsTheOldAppsCommandsBack() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      command("c-pending", "message.dispatch", "m-pending", payload, "Uncertain", 20, 2, 21)
    }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val vault = MemoryVault()
    val first = temp.open(backgroundScope, dispatcher, vault)
    assertIs<LegacyImportResult.Imported>(first.importLegacy(::exists, MemoryLegacySecrets(mapOf(e1 to desk))))
    first.fullReset()
    assertTrue(vault.secrets.isEmpty())
    val reopened = temp.open(backgroundScope, dispatcher, vault)
    assertEquals(LegacyImportResult.NothingToImport, reopened.importLegacy(::exists, null))
    assertEquals(emptyList(), reopened.user.registrations())
    assertEquals(false, File(temp.paths.legacy + "-wal").exists() || File(temp.paths.legacy).exists())
    reopened.close()
  }

  @Test
  fun aFailureBeforeTheCommitLeavesNoRegistrationAndNoSecretAndTheNextStartImports() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      host("e2", "Lab", "https://lab", 12)
      command("c-pending", "message.dispatch", "m-pending", payload, "Uncertain", 20, 2, 21)
    }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val vault = MemoryVault()
    val lab = desk.copy(environmentId = e2, origin = "https://lab", accessToken = "token-lab")
    val secrets = MemoryLegacySecrets(mapOf(e1 to desk, e2 to lab)).apply { failing += e2 }
    val first = temp.open(backgroundScope, dispatcher, vault)
    assertEquals(LegacyImportResult.Delayed, first.importLegacy(::exists, secrets))
    assertEquals(emptyList(), first.user.registrations())
    assertEquals(emptyList(), first.user.operations(e1))
    first.close()
    secrets.failing.clear()
    val second = temp.open(backgroundScope, dispatcher, vault)
    second.releaseAbandoned()
    assertEquals(emptyMap(), vault.secrets, "the secret staged before the failure is gone")
    assertEquals(LegacyImportResult.Imported(hosts = 2, messages = 1, unverified = 0, needPairing = 0), second.importLegacy(::exists, secrets))
    assertEquals(second.user.registrations().map { it.credential }.toSet(), vault.secrets.keys)
    second.close()
  }

  @Test
  fun aFileThatIsNotADatabaseGivesOneNoticeThatSurvivesARestartUntilAcknowledgedAndIsNeverRetried() = runTest {
    val temp = TempStorage()
    File(temp.paths.legacy).writeText("this is not a database, it only shares the name")
    val dispatcher = StandardTestDispatcher(testScheduler)
    val first = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.Unreadable, first.importLegacy(::exists, null))
    first.close()
    File(temp.paths.legacy).delete()
    OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://desk", 11) }
    val second = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.Unreadable, second.importLegacy(::exists, null), "the notice again, and no new attempt")
    assertEquals(emptyList(), second.user.registrations())
    second.acknowledgeLegacyUnreadable()
    second.close()
    val third = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.AlreadyImported, third.importLegacy(::exists, null))
    assertEquals(emptyList(), third.user.registrations())
    third.close()
  }

  @Test
  fun aLockedDatabaseIsDelayedWritesNoMarkerAndTheNextStartImportsAndThreeInARowEndAsUnreadable() = runTest {
    for (later in listOf("unlocked", "still locked")) {
      val temp = TempStorage()
      OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://desk", 11) }
      val dispatcher = StandardTestDispatcher(testScheduler)
      val lock = BundledSQLiteDriver().open(temp.paths.legacy)
      lock.execSQL("BEGIN EXCLUSIVE")
      lock.execSQL("UPDATE environments SET label = 'Desk'")
      for (start in 1..2) {
        val storage = temp.open(backgroundScope, dispatcher)
        assertEquals(LegacyImportResult.Delayed, storage.importLegacy(::exists, null), "$later, start $start")
        assertEquals(emptyList(), storage.user.registrations())
        storage.close()
      }
      if (later == "unlocked") {
        lock.execSQL("ROLLBACK")
        lock.close()
      }
      val third = temp.open(backgroundScope, dispatcher)
      val result = third.importLegacy(::exists, null)
      if (later == "unlocked") assertEquals(LegacyImportResult.Imported(hosts = 1, messages = 0, unverified = 0, needPairing = 1), result)
      else assertEquals(LegacyImportResult.Unreadable, result, "the third failed start")
      third.close()
      if (later == "still locked") {
        lock.execSQL("ROLLBACK")
        lock.close()
      }
    }
  }

  @Test
  fun aMessageWhosePayloadNamesAnotherThreadOrHasNoTextOrDoesNotParseImportsDiscardOnlyAndItsHostsEngineStarts() = runTest {
    val rig = EngineRig(this)
    OldDatabase.write(rig.temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      command("c-other", "message.dispatch", "m-c-other", message("c-other", thread = "t2"), "Queued", 20, 0, null)
      command("c-blank", "message.dispatch", "m-c-blank", message("c-blank", text = " "), "Queued", 21, 0, null)
      command("c-broken", "message.dispatch", "m-c-broken", "{\"type\":", "Queued", 22, 0, null)
      command("c-good", "message.dispatch", "m-c-good", message("c-good"), "Queued", 23, 0, null)
    }
    rig.start()
    assertEquals(LegacyImportResult.Imported(hosts = 0, messages = 1, unverified = 3, needPairing = 0), rig.storage.importLegacy(::exists, null))
    rig.restart()
    rig.pass(1_000)
    val kinds = rig.engine.receipts.value.values.associate { it.id.value to it.kind }
    assertEquals(listOf("c-good"), kinds.filterValues { it is OperationKind.Message }.keys.toList())
    assertEquals(setOf("c-other", "c-blank", "c-broken"), kinds.filterValues { it == OperationKind.ImportedControl }.keys)
    assertEquals(emptyList(), rig.host.requestsFor("orchestration.dispatchCommand"), "nothing imported leaves by itself")
    rig.assertQuiet()
  }

  @Test
  fun twoCommandsWithOneMessageIdImportOneMessageAndOneDiscardOnlyItem() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      command("c-later", "message.dispatch", "m-same", message("c-later", messageId = "m-same", text = "later"), "Queued", 30, 0, null)
      command("c-first", "message.dispatch", "m-same", message("c-first", messageId = "m-same", text = "first"), "Queued", 20, 0, null)
    }
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(LegacyImportResult.Imported(hosts = 1, messages = 1, unverified = 1, needPairing = 1), storage.importLegacy(::exists, null))
    val imported = storage.user.operations(e1).associate { it.commandId to it.kind }
    assertEquals("first", assertIs<OperationKind.Message>(imported["c-first"]).text, "the oldest is the message")
    assertEquals(OperationKind.ImportedControl, imported["c-later"])
    storage.close()
  }

  @Test
  fun aCommandWithAnUnknownModeImportsDiscardOnly() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) {
      host("e1", "Desk", "https://desk", 11)
      command("c-odd", "message.dispatch", "m-c-odd", message("c-odd", mode = """{"type":"interrupt_and_send"}""", intent = ""), "Queued", 20, 0, null)
      command("c-mixed", "message.dispatch", "m-c-mixed", message("c-mixed", mode = """{"type":"queue_after_active"}"""), "Queued", 21, 0, null)
    }
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.importLegacy(::exists, null)
    assertEquals(listOf(OperationKind.ImportedControl, OperationKind.ImportedControl), storage.user.operations(e1).map { it.kind })
    storage.close()
  }

  @Test
  fun aCancelledImportCountsNoTry() = runTest {
    val temp = TempStorage()
    OldDatabase.write(temp.paths.legacy, 2) { host("e1", "Desk", "https://desk", 11) }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val secrets = MemoryLegacySecrets(mapOf(e1 to desk)).apply { gate = CompletableDeferred() }
    val first = temp.open(backgroundScope, dispatcher)
    val cancelled = async { first.importLegacy(::exists, secrets) }
    testScheduler.runCurrent()
    cancelled.cancel()
    testScheduler.runCurrent()
    first.close()
    secrets.gate = null
    secrets.failing += e1
    for (start in 1..2) {
      val storage = temp.open(backgroundScope, dispatcher)
      assertEquals(LegacyImportResult.Delayed, storage.importLegacy(::exists, secrets), "start $start after the cancelled one")
      storage.close()
    }
    val third = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.Imported(hosts = 1, messages = 0, unverified = 0, needPairing = 1), third.importLegacy(::exists, secrets), "the third counted try imports without the credential")
    third.close()
  }
}

/** The old app's fast.db, written from its schema-1 and schema-2 DDL as captured from `store/Database.kt` before its deletion. */
internal object OldDatabase {
  private val shared =
    listOf(
      "CREATE TABLE IF NOT EXISTS environments(id TEXT PRIMARY KEY, label TEXT NOT NULL, origin TEXT NOT NULL, descriptor TEXT NOT NULL, added_at INTEGER NOT NULL) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS shell_state(env TEXT PRIMARY KEY, sequence INTEGER NOT NULL) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS shell_projects(env TEXT NOT NULL, id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, id)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS shell_threads(env TEXT NOT NULL, id TEXT NOT NULL, location TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, id)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS list_rows(env TEXT NOT NULL, thread TEXT NOT NULL, row TEXT NOT NULL, PRIMARY KEY(env, thread)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS thread_state(env TEXT NOT NULL, thread TEXT NOT NULL, sequence INTEGER NOT NULL, meta TEXT NOT NULL, visible TEXT NOT NULL, screen TEXT NOT NULL, PRIMARY KEY(env, thread)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS thread_records(env TEXT NOT NULL, thread TEXT NOT NULL, coll INTEGER NOT NULL, id TEXT NOT NULL, ord INTEGER NOT NULL, json TEXT NOT NULL, PRIMARY KEY(env, thread, coll, id)) WITHOUT ROWID",
      "CREATE TABLE IF NOT EXISTS feed_rows(env TEXT NOT NULL, thread TEXT NOT NULL, sort_key INTEGER NOT NULL, key TEXT NOT NULL, fold_key TEXT, revision INTEGER NOT NULL, row TEXT NOT NULL, PRIMARY KEY(env, thread, sort_key)) WITHOUT ROWID",
    )
  private val outbox1 = "CREATE TABLE IF NOT EXISTS outbox(command_id TEXT PRIMARY KEY, env TEXT NOT NULL, thread TEXT NOT NULL, kind TEXT NOT NULL, message_id TEXT, payload TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL) WITHOUT ROWID"
  private val outbox2 = "CREATE TABLE IF NOT EXISTS outbox(command_id TEXT PRIMARY KEY, env TEXT NOT NULL, thread TEXT NOT NULL, kind TEXT NOT NULL, message_id TEXT, payload TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL, first_sent_at INTEGER) WITHOUT ROWID"
  private const val INDEX = "CREATE INDEX IF NOT EXISTS outbox_thread ON outbox(env, thread)"

  class Rows(private val sql: Sql, private val schema: Int) {
    fun host(id: String, label: String, origin: String, addedAt: Long) =
      sql.exec("INSERT INTO environments(id, label, origin, descriptor, added_at) VALUES (?, ?, ?, '{\"v\":2}', ?)", id, label, origin, addedAt)

    fun command(commandId: String, kind: String, messageId: String?, payload: String, state: String, createdAt: Long, attempts: Long, firstSentAt: Long?) =
      if (schema == 1) sql.exec("INSERT INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts) VALUES (?, 'e1', 't1', ?, ?, ?, ?, ?, ?)", commandId, kind, messageId, payload, state, createdAt, attempts)
      else sql.exec("INSERT INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts, first_sent_at) VALUES (?, 'e1', 't1', ?, ?, ?, ?, ?, ?, ?)", commandId, kind, messageId, payload, state, createdAt, attempts, firstSentAt)
  }

  fun write(path: String, schema: Int, rows: Rows.() -> Unit) {
    val sql = Sql(BundledSQLiteDriver().open(path))
    try {
      for (statement in shared + (if (schema == 1) outbox1 else outbox2) + INDEX) sql.script(statement)
      sql.script("PRAGMA user_version=$schema")
      Rows(sql, schema).rows()
    } finally {
      sql.close()
    }
  }
}
