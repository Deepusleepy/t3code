package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.SharedImage
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.SubmitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class UserStoreTest {
  private val env = EnvironmentId("e1")
  private val thread = ThreadId("t1")
  private val owner = Owner(env, 1)

  private fun submission(id: String, revision: Long, text: String = "hello", gen: Long = 1, remainder: DraftRemainder? = null) =
    NewSubmission(OperationId(id), held(Owner(env, gen)), thread, "m-$id", text, revision, "c-$id", """{"commandId":"c-$id","text":"$text"}""", 5, remainder = remainder)

  @Test
  fun generationsAreNeverReusedAcrossRepairAndForget() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val first = storage.pair("e1").owner.gen
    val repaired = storage.pair("e1").owner.gen
    storage.forgetHost(env)
    val again = storage.pair("e1").owner.gen
    val other = storage.pair("e2").owner.gen
    assertEquals(4, listOf(first, repaired, again, other).toSet().size)
    assertTrue(first < repaired && repaired < again && again < other)
    storage.close()
  }

  @Test
  fun aRetiredHostCannotRestoreOrClearItsReplacementSelection() = runTest {
    val temp = TempStorage()
    val driver = BundledSQLiteDriver()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver)
    val original = storage.pair("e1").owner
    val user = storage.user
    user.selectConnect(original, "connect.old", 1)
    storage.forgetHost(env)
    assertFailsWith<GrantRevoked> { user.selectConnect(original, "connect.old", 1) }
    assertTrue(UserStore.connectSelections(driver, temp.paths.user).isEmpty())
    val replacement = storage.pair("e1").owner
    user.selectConnect(replacement, "connect.new", 2)
    assertFailsWith<GrantRevoked> { user.selectConnect(original, null, null) }
    assertTrue(UserStore.selected(UserStore.connectSelections(driver, temp.paths.user), env, "connect.new", 2))
    val stale = UserStore.connectSelections(driver, temp.paths.user)
    user.selectConnect(replacement, "connect.new", 3)
    UserStore.removeConnectSelections(driver, temp.paths.user, stale)
    assertTrue(UserStore.selected(UserStore.connectSelections(driver, temp.paths.user), env, "connect.new", 3))
    user.selectConnect(replacement, null, null)
    assertTrue(UserStore.connectSelections(driver, temp.paths.user).isEmpty())
    storage.close()
  }

  @Test
  fun forgettingReturnsAGenerationAboveEveryGrantTheHostHadAndBelowTheNextOne() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val repaired = storage.pair("e1").owner.gen
    val retiredBelow = storage.user.forget(env)
    assertTrue(retiredBelow > repaired, "every grant the host had reads as retired")
    assertEquals(retiredBelow, storage.pair("e1").owner.gen, "the next grant does not")
    storage.close()
  }

  @Test
  fun aSendClearsOnlyTheDraftRevisionItCommitted() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertTrue(user.saveDraft(held(owner), thread, 1, "hello"))
    assertTrue(user.saveDraft(held(owner), thread, 2, "hello wor"))
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 1)))
    assertEquals("hello wor", user.draft(env, thread)?.text)
    assertIs<SubmitResult.Submitted>(user.submit(submission("b", 2)))
    assertNull(user.draft(env, thread)?.text)
    storage.close()
  }

  @Test
  fun aSubmitLeavesExactlyTheTextThatWasNotSentAsTheDraft() = runTest {
    val temp = TempStorage()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertTrue(user.saveDraft(held(owner), thread, 2, "hello world"))
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 2, remainder = DraftRemainder(3, "world"))))
    assertEquals(Draft(3, "world", SentRevision(2, OperationId("a"))), user.draft(env, thread), "text waiting to be claimed stays")
    assertTrue(user.saveDraft(held(owner), thread, 5, "world again"))
    assertIs<SubmitResult.Submitted>(user.submit(submission("b", 4, text = "world", remainder = DraftRemainder(6, "again"))))
    assertEquals(Draft(6, "again", SentRevision(4, OperationId("b"))), user.draft(env, thread), "a save that held the sent text at a newer revision does not bring it back")
    assertIs<SubmitResult.Submitted>(user.submit(submission("c", 7, text = "again", remainder = DraftRemainder(8, " "))))
    assertEquals(Draft(8, null, SentRevision(7, OperationId("c"))), user.draft(env, thread))
    assertTrue(user.saveDraft(held(owner), thread, 10, "typed later"))
    assertEquals(SubmitResult.Stale, user.submit(submission("d", 9, text = "x", remainder = DraftRemainder(10, ""))))
    assertEquals(Draft(10, "typed later", SentRevision(7, OperationId("c"))), user.draft(env, thread), "a remainder at or below the stored revision writes nothing")
    assertEquals(listOf("a", "b", "c"), user.operations(env).map { it.id.value })
    withConnection(temp.paths.user) { it.execSQL("CREATE TRIGGER no_draft BEFORE UPDATE ON drafts BEGIN SELECT RAISE(ABORT, 'disk says no'); END") }
    val failed = runCatching { user.submit(submission("e", 11, text = "typed later", remainder = DraftRemainder(12, ""))) }
    assertTrue(failed.getOrNull() !is SubmitResult.Submitted, "$failed")
    assertEquals(listOf("a", "b", "c"), user.operations(env).map { it.id.value }, "a draft write that failed takes its outbox row with it")
    assertEquals(Draft(10, "typed later", SentRevision(7, OperationId("c"))), user.draft(env, thread))
    storage.close()
  }

  @Test
  fun aDelayedAutosaveNeverResurrectsSentText() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 3)))
    assertEquals(false, user.saveDraft(held(owner), thread, 3, "hello"))
    assertEquals(false, user.saveDraft(held(owner), thread, 2, "hel"))
    assertNull(user.draft(env, thread)?.text)
    assertTrue(user.saveDraft(held(owner), thread, 4, "next"))
    assertEquals("next", user.draft(env, thread)?.text)
    storage.close()
  }

  @Test
  fun nothingIsWrittenThroughAGrantThatWasPairedAgainOrForgotten() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val old = storage.pair("e1").owner
    val user = storage.user
    val id = OperationId("a")
    assertTrue(user.saveDraft(held(old), thread, 1, "draft"))
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 2, gen = old.gen)))
    val newer = storage.pair("e1").owner
    val stored = user.operations(env)
    val writes: List<suspend () -> Any?> =
      listOf(
        { user.saveRoutes(old, listOf("https://old.example"), "https://old.example") },
        { user.startAttempts(held(old), listOf(id to 3), 9) },
        { user.refundAttempts(held(old), listOf(AttemptRefund(id, 0, neverLeft = true, withheld = OverReason.TargetRunEnded))) },
        { user.markFailed(held(old), id) },
        { user.markRejected(held(old), id, "OrchestratorCommandRejectedError") },
        { user.markWithheld(held(old), id, OverReason.TargetRunEnded) },
        { user.markUnconfirmed(held(old), id, OverReason.TargetRunEnded) },
        { user.reopen(held(old), id) },
        { user.requeue(held(old), id, "c-again", "{}") },
        { user.confirmMessage(held(old), id) },
        { user.discard(held(old), id) },
        { user.settle(held(old), id) },
      )
    for (write in writes) assertFailsWith<GrantRevoked> { write() }
    assertEquals(false, user.saveDraft(held(old), thread, 3, "late"))
    assertEquals(SubmitResult.NotRegistered, user.submit(submission("b", 3, gen = old.gen)))
    assertEquals(stored, user.operations(env))
    assertEquals(Draft(2, null, SentRevision(2, id)), user.draft(env, thread))
    storage.forgetHost(env)
    assertEquals(false, user.saveDraft(held(newer), thread, 4, "forgotten"))
    assertNull(user.draft(env, thread))
    storage.close()
  }

  @Test
  fun aDoubleTapOnOneRevisionEnqueuesOnceEvenAfterTheFirstIsGone() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 1)))
    assertEquals(SubmitResult.Duplicate(OperationId("a")), user.submit(submission("b", 1)))
    user.discard(held(owner), OperationId("a"))
    assertEquals(SubmitResult.Duplicate(OperationId("a")), user.submit(submission("c", 1)))
    assertEquals(SubmitResult.Stale, user.submit(submission("d", 0)))
    assertEquals(emptyList(), user.operations(env))
    assertEquals(SentRevision(1, OperationId("a")), user.draft(env, thread)?.sent)
    storage.close()
  }

  @Test
  fun submissionsAreStoredOnlyThroughTheGrantTheHostHasNow() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(SubmitResult.NotRegistered, storage.user.submit(submission("a", 1)))
    val gen = storage.pair("e1").owner.gen
    val created = storage.user.submit(submission("a", 1, gen = gen)) as SubmitResult.Submitted
    assertEquals(gen, created.operation.gen)
    assertEquals("c-a", created.operation.commandId)
    val pairedAgain = storage.pair("e1").owner.gen
    assertEquals(SubmitResult.NotRegistered, storage.user.submit(submission("b", 2, gen = gen)))
    assertEquals(listOf(OperationId("a")), storage.user.operations(env).map { it.id })
    assertIs<SubmitResult.Submitted>(storage.user.submit(submission("b", 2, gen = pairedAgain)))
    storage.close()
  }

  @Test
  fun aFileFromANewerBuildIsRefusedAndLeftIntact() = runTest {
    val temp = TempStorage()
    BundledSQLiteDriver().open(temp.paths.user).apply {
      execSQL("CREATE TABLE future(x)")
      execSQL("PRAGMA user_version=99")
      close()
    }
    val refused = assertFailsWith<UnsupportedDowngrade> { UserStore.open(BundledSQLiteDriver(), temp.paths.user, StandardTestDispatcher(testScheduler)) }
    assertEquals(99, refused.found)
    val connection = BundledSQLiteDriver().open(temp.paths.user)
    val tables = connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { buildList { while (it.step()) add(it.getText(0)) } }
    connection.close()
    assertEquals(listOf("future"), tables)
  }

  @Test
  fun everyRowReadAtStartComesBackWholeHoweverLongAndCostsNoOtherRow() = runTest {
    val temp = TempStorage()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler))
    val owner = storage.pair("e1").owner
    val long = "é\u0000🙂".repeat(500_000)
    storage.user.saveFactsAndConfigCache(owner, long, long)
    storage.user.keepThreadAction("a1", owner, Blob.adopt(long.encodeToByteArray()))
    for (text in listOf("short", long)) {
      storage.user.saveLaunchDraft(StoredLaunchDraft(text.take(5), null, null, false, null, null, null, null, null, null, text, "t", "c", "m", text, needsHost = false, tried = false, thrown = false, touchedAtMs = 1))
    }
    storage.close()
    val startup = UserStore.open(CountingDriver(), temp.paths.user, StandardTestDispatcher(testScheduler)).also { it.first.close() }.second
    assertEquals(setOf("short" to "short", long to long), startup.launchDrafts.map { it.text to it.sent }.toSet())
    assertEquals(listOf(long, long), listOf(startup.facts[env], startup.configCaches[env]))
    assertEquals(Blob.adopt(long.encodeToByteArray()), startup.threadActions.single())
  }

  @Test
  fun aFileOfTheFirstSchemaKeepsItsOutboxAndThenStoresWhatTheUserWasTold() = runTest {
    val temp = TempStorage()
    UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, UserStore.migrations.take(1)).close()
    withConnection(temp.paths.user) { connection ->
      connection.execSQL("INSERT INTO registrations(env, gen, label, origin, descriptor, credential, added_at) VALUES ('e1', 1, 'Host', 'https://e1.example', '{}', 'cred', 1)")
      for ((seq, op, status, rejection, attempts) in listOf(listOf(1, "a", "Pending", null, 0), listOf(2, "b", "Pending", null, 2), listOf(3, "c", "Failed", null, 3), listOf(4, "d", "Rejected", "OrchestratorCommandRejectedError", 1))) {
        connection.execSQL(
          "INSERT INTO outbox(seq, op, env, thread, gen, message_id, text, draft_revision, command_id, payload, status, rejection, attempts, first_sent_at, created_at) " +
            "VALUES ($seq, '$op', 'e1', 't1', 1, 'm-$op', 'text $op', $seq, 'c-$op', '{}', '$status', ${rejection?.let { "'$it'" }}, $attempts, ${if (attempts == 0) null else 9}, 5)"
        )
      }
    }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val user = UserStore.open(BundledSQLiteDriver(), temp.paths.user, dispatcher).first
    assertEquals(listOf("https://e1.example"), user.registration(env)?.routes)
    val kept = user.operations(env)
    assertEquals(listOf("a", "b", "c", "d"), kept.map { it.id.value })
    assertEquals(listOf(ReceiptStatus.Saved, ReceiptStatus.Uncertain, ReceiptStatus.Failed, ReceiptStatus.Rejected("OrchestratorCommandRejectedError")), kept.map { it.status })
    assertEquals(listOf("c-a" to 0, "c-b" to 2, "c-c" to 3, "c-d" to 1), kept.map { it.commandId to it.attempts })
    assertEquals(listOf(1L, 2L, 3L, 4L), kept.map { it.order })
    user.markWithheld(held(owner), OperationId("a"), OverReason.TargetRunEnded)
    user.markUnconfirmed(held(owner), OperationId("b"), OverReason.TargetRunEnded)
    user.close()
    val again = UserStore.open(BundledSQLiteDriver(), temp.paths.user, dispatcher).first
    assertEquals(
      listOf(ReceiptStatus.Withheld(OverReason.TargetRunEnded), ReceiptStatus.Unconfirmed(OverReason.TargetRunEnded), ReceiptStatus.Failed, ReceiptStatus.Rejected("OrchestratorCommandRejectedError")),
      again.operations(env).map { it.status },
    )
    assertEquals(listOf("c-a", "c-b"), again.operations(env).take(2).map { it.commandId })
    again.close()
    withConnection(temp.paths.user) { connection ->
      assertEquals(UserStore.migrations.last().version.toLong(), connection.prepare("PRAGMA user_version").use { it.step(); it.getLong(0) })
      assertTrue(runCatching { connection.execSQL("UPDATE outbox SET reason = NULL WHERE op = 'a'") }.isFailure, "a withheld row always says why")
      assertTrue(runCatching { connection.execSQL("UPDATE outbox SET status = 'Sent' WHERE op = 'c'") }.isFailure)
    }
    val refused = assertFailsWith<UnsupportedDowngrade> { UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, UserStore.migrations.take(1)) }
    assertEquals(UserStore.migrations.last().version, refused.found)
  }

  private class FromOneDraft(val drafts: List<StoredLaunchDraft>, val last: StoredLaunchLast?, val images: Map<String, List<String>>)

  /** What this build makes of a file in the format that held one launch draft. [images] are its images' ids by the key they had. */
  private suspend fun TestScope.fromOneDraft(draft: String?, vararg images: Pair<String, String>): FromOneDraft {
    val temp = TempStorage()
    UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, UserStore.migrations.takeWhile { it.version <= 12 }).close()
    withConnection(temp.paths.user) { connection ->
      connection.execSQL("INSERT INTO kept_actions(seq, id, env, action) VALUES (1, 'a1', 'e1', x'01')")
      draft?.let { connection.execSQL("INSERT INTO launch_draft(slot, revision, env, project, scratch, instance, model, runtime, plan, workspace, text, thread, command, message, sent, last_instance, last_model, needs_host) VALUES (1, 7, $it)") }
      images.forEachIndexed { ord, (key, id) ->
        connection.execSQL("INSERT INTO images(id, kind, env, key, ord, name, mime, size, width, height, path, thumb, created_at) VALUES ('$id', 1, NULL, '$key', $ord, '$id.png', 'image/png', 1, 1, 1, 'own/$id', 'own/$id.thumb', 5)")
      }
    }
    val (user, startup) = UserStore.open(BundledSQLiteDriver(), temp.paths.user, StandardTestDispatcher(testScheduler))
    assertEquals(1, startup.threadActions.size, "a thread action waiting to be sent is still there")
    val held = startup.launchDrafts.associate { row -> row.id to user.images(ImageSlot.Launch(row.id)).map { it.id } }
    assertEquals(startup.launchDrafts.map { it.images }, held.values.map { it.size })
    assertEquals(images.map { it.second }.toSet(), held.values.flatten().toSet(), "no image is left behind")
    user.close()
    return FromOneDraft(startup.launchDrafts, startup.launchLast, held)
  }

  @Test
  fun theOneDraftOfTheLastFormatIsStillThereWithItsPicksAndImages() = runTest {
    val held = fromOneDraft("'e1', 'p1', 0, 'codex', 'gpt', 'ApprovalRequired', 1, 'NewWorktree', 'Half a thought', 't-1', 'c-1', 'm-1', NULL, 'codex', 'gpt-last', 0", "" to "i1", "kept" to "i2")
    val draft = held.drafts.single()
    assertEquals(StoredLaunchDraft("t-1", "e1", "p1", false, "codex", "gpt", "ApprovalRequired", true, "NewWorktree", null, "Half a thought", "t-1", "c-1", "m-1", null, needsHost = false, tried = false, thrown = false, touchedAtMs = draft.touchedAtMs, images = 2), draft)
    assertEquals(listOf("i1", "i2"), held.images["t-1"])
    assertEquals(StoredLaunchLast("e1", "p1", false, "codex", "gpt-last"), held.last)
  }

  @Test
  fun aLaunchThatWasOutInTheLastFormatStaysThatLaunchAndWhatWaitedBesideItBecomesADraft() = runTest {
    val held = fromOneDraft("'e1', NULL, 1, NULL, NULL, NULL, NULL, NULL, 'Shared meanwhile', 't-1', 'c-1', 'm-1', '{\"commandId\":\"c-1\"}', NULL, NULL, 0", "" to "i1", "kept" to "i2")
    val (out, waiting) = held.drafts.partition { it.sent != null }.let { (a, b) -> a.single() to b.single() }
    assertEquals(listOf("t-1", "t-1", "c-1", "m-1", "{\"commandId\":\"c-1\"}", ""), listOf(out.id, out.threadId, out.commandId, out.messageId, out.sent, out.text))
    assertEquals("Shared meanwhile" to "e1", waiting.text to waiting.environment)
    assertTrue(waiting.scratch && waiting.id != out.id && waiting.threadId != out.threadId && waiting.commandId != out.commandId)
    assertEquals(listOf(listOf("i1"), listOf("i2")), listOf(held.images[out.id], held.images[waiting.id]))
  }

  @Test
  fun anEmptyDraftOfTheLastFormatLeavesOnlyWhereTheNextThreadStarts() = runTest {
    val held = fromOneDraft("'e1', 'p1', 0, NULL, NULL, NULL, NULL, NULL, ' ', 't-1', 'c-1', 'm-1', NULL, 'codex', 'gpt', 0")
    assertEquals(emptyList(), held.drafts)
    assertEquals(StoredLaunchLast("e1", "p1", false, "codex", "gpt"), held.last)
    assertEquals(null, fromOneDraft(null).last)
  }

  @Test
  fun imagesTheLastFormatHeldWithoutADraftAndADraftWithoutAHostAreBothKept() = runTest {
    assertEquals(listOf("i1", "i2"), fromOneDraft(null, "" to "i1", "kept" to "i2").images.values.single())
    val homeless = fromOneDraft("NULL, NULL, 0, NULL, NULL, NULL, NULL, NULL, 'No home', 't-1', 'c-1', 'm-1', NULL, NULL, NULL, 1").drafts.single()
    assertEquals(Triple("No home", null, true), Triple(homeless.text, homeless.environment, homeless.needsHost))
  }

  @Test
  fun aShareIsKnownByItsTextAndEachImageUntilAMonthAfterItWasStored() = runTest {
    val temp = TempStorage()
    UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, UserStore.migrations.takeWhile { it.version <= 12 }).close()
    val user = UserStore.open(BundledSQLiteDriver(), temp.paths.user, StandardTestDispatcher(testScheduler)).first
    fun draft(id: String, atMs: Long) = StoredLaunchDraft(id, null, null, false, null, null, null, null, null, null, "Text", "t-$id", "c-$id", "m-$id", null, needsHost = false, tried = false, thrown = false, touchedAtMs = atMs)
    fun image(id: String) = LocalImage(id, "$id.png", "image/png", 1, 1, 1, "own/$id", "own/$id.thumb")
    assertNull(user.shared("s1"))
    user.saveLaunchDraft(draft("d1", 5), setOf("s1"))
    assertTrue(user.addImage(ImageSlot.Launch("d1"), image("i3"), 6, SharedImage("s1", 3) { null }))
    assertEquals(StoredShare("d1", setOf(3)), user.shared("s1"))
    user.saveLaunchDraft(draft("d2", 40L * 24 * 3_600_000), setOf("s2"))
    assertNull(user.shared("s1"))
    assertEquals(StoredShare("d2", emptySet()), user.shared("s2"))
    user.close()
  }

  @Test
  fun aClosedStoreRefusesReadsInsteadOfAnsweringFromMemory() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    assertEquals(listOf("e1"), storage.user.registrations().map { it.owner.env.value })
    storage.close()
    assertFails { storage.user.registrations() }
    assertFails { storage.user.registration(EnvironmentId("e1")) }
  }

  @Test
  fun reopeningTheCurrentSchemaRestoresWalAfterAFileCopy() = runTest {
    val temp = TempStorage()
    val driver = BundledSQLiteDriver()
    val dispatcher = StandardTestDispatcher(testScheduler)
    UserStore.open(driver, temp.paths.user, dispatcher).first.close()
    withConnection(temp.paths.user) { it.execSQL("PRAGMA journal_mode=DELETE") }
    UserStore.open(driver, temp.paths.user, dispatcher).first.close()
    withConnection(temp.paths.user) { db ->
      db.prepare("PRAGMA journal_mode").use {
        assertTrue(it.step())
        assertEquals("wal", it.getText(0))
      }
    }
  }
}
