package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.engine.CacheBasis
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.engine.Residency
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.readTestResource
import dev.deepu.fast.core.testing.shellValues
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
  fun forgettingAHostRemovesItsDraftsOutboxCacheAndSecret() = runTest {
    val vault = MemoryVault()
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    val owner = storage.pair("e1").owner
    storage.pair("e2")
    storage.user.saveDraft(held(owner), thread, 1, "draft")
    storage.user.submit(NewSubmission(OperationId("op"), held(owner), thread, "m", "text", 2, "c", "{}", 1))
    storage.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(1)), 1, null, Blob.adopt(byteArrayOf(1))))
    storage.cache.flush()
    storage.forgetHost(env)
    assertTrue(storage.clearForgotten(Blobs.NONE) { throw it })
    assertNull(storage.user.registration(env))
    assertNull(storage.user.draft(env, thread))
    assertEquals(emptyList(), storage.user.operations(env))
    assertNull(storage.cache.paint(owner, thread))
    assertEquals(1, vault.secrets.size)
    storage.cache.submit(CacheChange.ThreadBase(owner, thread, 2, Blob.adopt(byteArrayOf(2)), 1, null, Blob.adopt(byteArrayOf(2))))
    storage.cache.flush()
    assertNull(storage.cache.paint(owner, thread), "a late write from the forgotten grant stays out")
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
    assertTrue(storage.clearForgotten(Blobs.NONE) { throw it })
    storage.cache.submit(CacheChange.ThreadBase(storage.pair("e2").owner, thread, 100, Blob.adopt(byteArrayOf(2)), 1, null, Blob.adopt(byteArrayOf(2))))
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
      storage.cache.submit(CacheChange.ThreadBase(owner, thread, 1, Blob.adopt(byteArrayOf(9)), 1, null, Blob.adopt(byteArrayOf(9))))
      storage.cache.flush()
      assertNotNull(storage.cache.paint(owner, thread))
      storage.close()
    }
  }

  @Test
  fun cleanupRunningDuringAPairingNeverDeletesTheNewSecret() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val crashed = CredentialRef("cred-crashed")
    val first = temp.open(backgroundScope, dispatcher, vault)
    val paired = first.pair("e2", secret = "kept")
    first.user.stageCredential(crashed)
    vault.write(crashed, "half-paired")
    first.close()
    val storage = temp.open(backgroundScope, dispatcher, vault)
    vault.holdAfterWrite = CompletableDeferred()
    val switching = async { storage.pair("e1", secret = "new") }
    testScheduler.runCurrent()
    val cleanup = async { storage.releaseAbandoned() }
    testScheduler.runCurrent()
    assertTrue(cleanup.isCompleted, "cleanup waits on no lock while the vault is slow")
    assertEquals(listOf(crashed), vault.deleted)
    vault.holdAfterWrite!!.complete(Unit)
    switching.await()
    val registration = assertNotNull(storage.user.registration(env))
    assertEquals(mapOf(paired.credential to "kept", registration.credential to "new"), vault.secrets)
    storage.close()
  }

  @Test
  fun fullResetDeletesEverySecretAndBothDatabases() = runTest {
    val temp = TempStorage()
    val vault = MemoryVault()
    val storage = temp.open(backgroundScope, StandardTestDispatcher(testScheduler), vault)
    storage.pair("e1")
    storage.pair("e2")
    storage.fullReset({ File(it).exists() }, Blobs.NONE, onError = { throw it })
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
    storage.forgetHost(env)
    val failures = ArrayList<Throwable>()
    assertFalse(storage.clearForgotten(Blobs.NONE, failures::add), "a forget whose cache rows stayed on disk must not report success")
    assertEquals(1, failures.size)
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

  /** Both files as the build of 21 December left them. */
  private fun TempStorage.holdsWhatThePhoneHolds() {
    for ((file, name) in listOf(paths.user to "user", paths.cache to "cache")) {
      withConnection(file) { connection -> readTestResource("stores/2026-12-21/$name.sql").lineSequence().filter { it.isNotBlank() }.forEach(connection::execSQL) }
    }
  }

  @Test
  fun interruptedOptionsUpgradeRollsBackAndPreservesTheExactLockedAttempt() = runTest {
    val temp = TempStorage().also { it.holdsWhatThePhoneHolds() }
    val driver = BundledSQLiteDriver()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val sent = """{ "commandId":"attempt", "extra":true, "text":"unchanged" }"""
    val before = UserStore.migrations.dropLast(1)
    assertEquals(15, before.last().version)
    val sql = UserStore.openUser(driver, temp.paths.user, before)
    sql.exec("UPDATE launch_drafts SET tried = 1, sent = ?", sent)
    sql.exec("INSERT INTO queued_edits VALUES (?, ?, ?, ?, ?)", env.value, thread.value, "r1", "queue", "")
    sql.close()
    val interrupted = Migration(16, UserStore.migrations.last().statements.take(1) + "INVALID SQL")
    assertFailsWith<Exception> { UserStore.openUser(driver, temp.paths.user, before + interrupted) }
    val (store, old) = UserStore.open(driver, temp.paths.user, dispatcher)
    val draft = old.launchDrafts.single()
    val last = assertNotNull(old.launchLast)
    assertNull(draft.options)
    assertNull(last.options)
    assertEquals(sent, draft.sent)
    assertTrue(draft.tried)
    assertEquals(1, draft.images)
    assertEquals("queue", old.queuedEdits.values.single().text)
    val options = """[{"id":"fast","value":false}]"""
    store.saveLaunchDraft(draft.copy(options = options))
    store.saveLaunchLast(last.copy(options = options))
    store.close()
    val (reopened, saved) = UserStore.open(driver, temp.paths.user, dispatcher)
    assertEquals(draft.copy(options = options), saved.launchDrafts.single())
    assertEquals(last.copy(options = options), saved.launchLast)
    reopened.close()
  }

  @Test
  fun upgradingFromVersion14KeepsUserDataAndReplacesOnlyTheOldCache() = runTest {
    val temp = TempStorage().also { it.holdsWhatThePhoneHolds() }
    val dispatcher = StandardTestDispatcher(testScheduler)
    val (user, previous) = UserStore.open(BundledSQLiteDriver(), temp.paths.user, dispatcher)
    assertTrue(previous.queuedEdits.isEmpty())
    assertFalse(previous.queuesFollowUps)
    val ref = ThreadRef(env, thread)
    val edit = QueuedEdit(RunId("r1"), "New wording\n漢字", setOf("first", "third"))
    user.keepQueuedEdit(ref, edit)
    user.queuesFollowUps(true)
    user.close()
    val storage = temp.open(backgroundScope, dispatcher)
    val startup = storage.takeStartup()
    assertEquals(mapOf(ref to edit), startup.queuedEdits)
    assertTrue(startup.queuesFollowUps)
    val host = assertNotNull(storage.user.registration(env))
    assertEquals(listOf("Workshop PC", "Desk", "http://192.168.1.20:3773"), listOf(host.label, host.nickname, host.preferred))
    assertEquals(listOf("https://pc.example:3773", "http://192.168.1.20:3773"), host.routes)
    assertEquals(emptyList(), storage.user.stagedRefs(), "its secret is not taken for an abandoned one")

    assertEquals(Golden.text("plain/HostConfig"), startup.facts[env])
    assertEquals("""{"digest":"d1"}""", startup.configCaches[env])
    val launch = startup.launchDrafts.single()
    assertEquals(listOf("A new thread, not sent", "p1", "NewWorktree", "main"), listOf(launch.text, launch.project, launch.workspace, launch.base))
    assertEquals(1, launch.images)
    assertEquals(StoredLaunchLast("e1", "p1", false, "codex", "gpt-5.4"), startup.launchLast)
    assertEquals(listOf(Blob.adopt(byteArrayOf(1, 2, 3))), startup.threadActions)

    assertEquals("Half a thought\nwith “quotes” and 漢字 🙂", storage.user.draft(env, thread)?.text)
    val queued = startup.operations.getValue(env)
    assertEquals(listOf("o-1" to ReceiptStatus.Saved, "o-2" to ReceiptStatus.Uncertain, "o-3" to ReceiptStatus.Saved), queued.map { it.id.value to it.status })
    assertEquals(listOf("Queued offline", "Sent, no answer yet", null), queued.map { (it.kind as? OperationKind.Message)?.text })
    assertEquals("rm -rf build", assertIs<ShownCard.Approval>(ModelBlobs.shown.decode(assertNotNull(queued.last().shown)).card).prompt)
    assertEquals(listOf("local-1"), storage.user.images(ImageSlot.Sent(env, "m-1")).map { it.id })

    val state = decodeSnapshot(Golden.json("trace/window").getValue("snapshot").toString())
    val list = (ShellReducer.reduce(null, shellValues("shell/snapshot").first()) as ShellReduction.Applied).state
    val old = assertNotNull(storage.cache.resumeBase(host.owner, thread))
    assertFailsWith<BlobFormatException> { ModelBlobs.thread.decode(old.resume) }
    assertFailsWith<BlobFormatException> { ModelBlobs.thread.decode(assertNotNull(storage.cache.paint(host.owner, thread))) }
    assertFailsWith<BlobFormatException> { ModelBlobs.shell.decode(assertNotNull(storage.cache.shell(host.owner)).state) }
    val paint = Residency.paintTail(state)
    storage.cache.submit(CacheChange.ThreadBase(host.owner, thread, 1, ModelBlobs.basis.encode(CacheBasis(host.owner, "test", null, OptInSet.None, ModelBlobs.FORMAT, 0)), state.cursor.value, ModelBlobs.thread.encode(paint), ModelBlobs.thread.encode(state)))
    storage.cache.submit(CacheChange.Shell(host.owner, 2, null, ModelBlobs.shell.encode(list)))
    storage.cache.flush()
    assertEquals(paint, ModelBlobs.thread.decode(assertNotNull(storage.cache.paint(host.owner, thread))))
    val base = assertNotNull(storage.cache.resumeBase(host.owner, thread))
    assertEquals(state.cursor.value, base.seq)
    assertEquals(state, ModelBlobs.thread.decode(base.resume))
    assertEquals(list, ModelBlobs.shell.decode(assertNotNull(storage.cache.shell(host.owner)).state))
    storage.close()
  }
}
