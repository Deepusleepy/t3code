package dev.deepu.fast.core.persist

import dev.deepu.fast.core.present.SendTarget
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.MessageId
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.store.Database
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class LegacyImportTest {
  private val decision = """{"type":"runtime-request.respond","commandId":"c-decision","threadId":"t1","requestId":"q1","decision":"accept"}"""
  private val payload =
    """{"type":"message.dispatch","commandId":"c-pending","threadId":"t1","messageId":"m-pending","text":"hi","attachments":[],"dispatchMode":{"type":"start_immediately"},"deliveryIntent":"auto"}"""

  private suspend fun writeLegacy(path: String) {
    val legacy = Database.open(BundledSQLiteDriver(), path)
    legacy.write {
      execute("INSERT INTO environments(id, label, origin, descriptor, added_at) VALUES ('e1', 'Desk', 'https://desk', '{\"v\":2}', 11)")
      val insert = "INSERT INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts, first_sent_at) VALUES (?, 'e1', 't1', ?, ?, ?, ?, ?, ?, ?)"
      execute(insert, "c-pending", "message.dispatch", "m-pending", payload, "Uncertain", 20L, 2L, 21L)
      execute(insert, "c-rejected", "message.dispatch", "m-rejected", "{}", "Rejected", 30L, 1L, 31L)
      execute(insert, "c-done", "message.dispatch", "m-done", "{}", "Accepted", 40L, 1L, 41L)
      execute(insert, "c-stop", "run.interrupt", null, "{}", "Queued", 50L, 0L, null)
      execute(insert, "c-decision", "runtime-request.respond", null, decision, "Uncertain", 60L, 1L, 61L)
    }
    legacy.close()
  }

  @Test
  fun hostsMessagesAndQueuedDecisionsArriveQuarantinedWithTheirExactIdentity() = runTest {
    val temp = TempStorage()
    writeLegacy(temp.paths.legacy)
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(LegacyImportResult.Imported, storage.importLegacy { File(it).exists() })
    val host = storage.user.registration(EnvironmentId("e1"))!!
    assertEquals(CredentialRef.legacy(EnvironmentId("e1")), host.credential)
    assertEquals("Desk" to 11L, host.label to host.addedAtMs)
    val imported = storage.user.operations(EnvironmentId("e1"))
    assertEquals(listOf("c-pending", "c-rejected", "c-decision"), imported.map { it.commandId })
    val queuedDecision = imported.last()
    assertEquals(OperationKind.ImportedControl, queuedDecision.kind)
    assertEquals(Triple(decision, 1, 61L), Triple(queuedDecision.payload, queuedDecision.attempts, queuedDecision.firstSentAtMs))
    val pending = imported.first()
    assertEquals(payload, pending.payload)
    assertEquals(Triple(2, 21L, 20L), Triple(pending.attempts, pending.firstSentAtMs, pending.createdAtMs))
    assertEquals(ThreadId("t1") to OperationKind.Message("m-pending", "hi", null, MessageShown(MessageId("m-pending"), "hi", emptyList(), SendTarget.Auto, 20L)), pending.thread to pending.kind)
    assertEquals(listOf(ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.Uncertain), imported.map { it.status }, "the old app kept no proof of a refusal, so its rejection never lets a retry use a new command id")
    assertEquals(listOf(UserStore.IMPORTED_GEN), imported.map { it.gen }.distinct())
    assertEquals(true, imported.all { it.gen < host.owner.gen }, "older than any grant, so held until confirmed")
    storage.close()
  }

  @Test
  fun theImportRunsOnceEvenAcrossARestart() = runTest {
    val temp = TempStorage()
    writeLegacy(temp.paths.legacy)
    val dispatcher = StandardTestDispatcher(testScheduler)
    val first = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.Imported, first.importLegacy { File(it).exists() })
    first.user.discard(held(checkNotNull(first.user.registration(EnvironmentId("e1"))).owner), OperationId("c-pending"))
    first.close()
    val second = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.AlreadyImported, second.importLegacy { File(it).exists() })
    assertEquals(listOf("c-rejected", "c-decision"), second.user.operations(EnvironmentId("e1")).map { it.commandId })
    second.close()
  }

  @Test
  fun aFreshInstallRecordsThatThereWasNothingToImport() = runTest {
    val temp = TempStorage()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(LegacyImportResult.NothingToImport, storage.importLegacy { File(it).exists() })
    writeLegacy(temp.paths.legacy)
    assertEquals(LegacyImportResult.AlreadyImported, storage.importLegacy { File(it).exists() })
    storage.close()
  }

  @Test
  fun aFullResetNeverBringsTheOldAppsCommandsBack() = runTest {
    val temp = TempStorage()
    writeLegacy(temp.paths.legacy)
    val dispatcher = StandardTestDispatcher(testScheduler)
    val first = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.Imported, first.importLegacy { File(it).exists() })
    first.fullReset()
    val reopened = temp.open(backgroundScope, dispatcher)
    assertEquals(LegacyImportResult.NothingToImport, reopened.importLegacy { File(it).exists() })
    assertEquals(emptyList(), reopened.user.registrations())
    assertEquals(false, File(temp.paths.legacy + "-wal").exists() || File(temp.paths.legacy).exists())
    reopened.close()
  }
}
