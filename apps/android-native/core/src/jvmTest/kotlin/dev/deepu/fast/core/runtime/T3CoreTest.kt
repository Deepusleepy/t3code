package dev.deepu.fast.core.runtime

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.MemoryLegacySecrets
import dev.deepu.fast.core.persist.OldDatabase
import dev.deepu.fast.core.persist.withConnection
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadStatus
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class T3CoreTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

  private fun CoreRig.visits(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "thread.visit" }.map { it.string("threadId") }

  private fun CoreRig.openConnections(): Int = host.connections.count { it.open }

  @Test
  fun pairListOpenSendAndTheReplyStreams() = runTest {
    val rig = CoreRig(this)
    val core = rig.start()
    assertIs<Startup.Ready>(core.startup.value)
    rig.pair()
    rig.pass()
    assertEquals(FakeWorld.TITLES.toSet(), core.threads.value.rows.map { it.title }.toSet())
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
    val screen = rig.screen(rig.ref(1))
    rig.pass()
    screen.assertStatus(ThreadStatus.Current)
    val before = screen.model.rows.size
    screen.type("Make it faster")
    assertTrue(screen.send())
    rig.settle()
    assertTrue(screen.model.rows.size > before, "the message shows in the turn after the tap")
    rig.pass(10_000)
    assertEquals(listOf("Make it faster"), rig.world.ledger.texts())
    assertTrue(screen.model.rows.last().key.isNotEmpty())
    screen.leave()
    rig.settle()
    rig.assertQuiet()
  }

  @Test
  fun aDraftSaveInFlightWhenAHostIsForgottenNeverReachesALaterPairing() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Plan of the old pairing")
    rig.disk.holding = true
    rig.pass(rig.bounds.draftSaveMs * 2)
    screen.type("Plan of the old pairing, edited")
    val forgetting = async { rig.core.forget(env) }
    rig.settle()
    rig.disk.release()
    rig.settle()
    forgetting.await()
    rig.pair()
    rig.pass(rig.bounds.draftSaveMs * 4)
    assertNull(rig.stored(ref).first?.text)
    val again = rig.screen(ref)
    rig.pass()
    assertEquals("", again.field)
    screen.leave()
    rig.pass(rig.bounds.draftSaveMs * 4)
    assertNull(rig.stored(ref).first?.text, "the screen of the old pairing writes nothing when it closes")
  }

  @Test
  fun aThreadOpenedWhileAForgetIsUnderWayIsEndedAndReadsNoDraft() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Plan of the old pairing")
    rig.disk.holding = true
    val forgetting = async { rig.core.forget(env) }
    rig.settle()
    val before = rig.driver.stepped.size
    val handle = rig.core.thread(ref)
    assertEquals(ThreadStatus.Unpaired, handle.model.value.status)
    assertNull(handle.send("Too late", handle.model.value.composer))
    rig.disk.release()
    rig.settle()
    forgetting.await()
    assertEquals(emptyList(), rig.driver.stepped.drop(before).filter { (_, sql) -> sql.trimStart().startsWith("SELECT") && sql.contains("FROM drafts") })
    rig.pair()
    rig.pass()
    val again = rig.screen(ref)
    rig.pass()
    assertEquals("", again.field)
    assertNull(rig.stored(ref).first?.text)
  }

  @Test
  fun aReportOfAnotherThreadsModelChangesNothing() = runTest {
    val rig = paired()
    val first = rig.screen(rig.ref(1)).apply { onScreen = false }
    val second = rig.screen(rig.ref(2)).apply { onScreen = false }
    rig.pass(1_000)
    first.assertStatus(ThreadStatus.Current)
    second.assertStatus(ThreadStatus.Current)
    first.handle.presented(second.model)
    rig.pass(1_000)
    assertEquals(emptyList(), rig.visits(), "a model of another thread is not a report")
    first.handle.presented(first.model)
    rig.pass(1_000)
    assertEquals(listOf(first.handle.ref.threadId.value), rig.visits(), "its own model is")
  }

  @Test
  fun aCardBehindOneThatCannotBeAnsweredIsAnswered() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-waiting" to null, "rq-blank" to " ", "rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    val cards = screen.model.requests
    assertEquals(listOf("rq-waiting" to false, "rq-blank" to false, "rq-deploy" to true), cards.map { it.request.value to it.answerable })
    val deploy = assertIs<ApprovalCard>(cards.last())
    screen.handle.act(ThreadAction.Respond(deploy.choices.first()))
    rig.pass(1_000)
    val answered = rig.world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }
    assertEquals(listOf<String?>("rq-deploy"), answered)
    assertEquals(listOf("rq-waiting", "rq-blank"), screen.model.requests.map { it.request.value })
  }

  private fun CoreRig.responses(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }

  @Test
  fun anEditorOfTheOldPairingCanNeitherChangeTheNewDraftNorAct() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val first = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    val deploy = assertIs<ApprovalCard>(first.model.requests.single())
    val composer = first.model.composer
    first.type("Plan A")
    rig.pass(rig.bounds.draftSaveMs * 2)
    rig.pair()
    rig.pass(1_000)
    val second = rig.screen(ref)
    rig.pass(1_000)
    assertEquals("Plan A", second.field)
    second.type("Plan A, then B")
    first.handle.act(ThreadAction.Respond(deploy.choices.first()))
    assertNull(first.handle.send("From the old composer", composer), "a send of the old pairing")
    assertNull(first.handle.claim(first.field))
    first.type("Plan A, edited late")
    first.leave()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Plan A, then B", rig.stored(ref).first?.text)
    assertEquals(emptyList(), rig.responses())
    assertEquals(emptyList(), rig.world.ledger.texts())
  }

  @Test
  fun aScreenStillActsAfterAShortLivedSecondHandleOnItsThreadCloses() = runTest {
    val rig = paired()
    val ref = rig.ref(3)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    rig.world.ask(ref.threadId.value, listOf("rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    rig.core.thread(ref).close()
    rig.pass(1_000)
    screen.handle.act(ThreadAction.Respond(assertIs<ApprovalCard>(screen.model.requests.single()).choices.first()))
    rig.pass(1_000)
    assertEquals(listOf<String?>("rq-deploy"), rig.responses())
  }

  @Test
  fun aWarmHandleSendsNoVisitUntilAScreenPresentsIt() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val warm = rig.core.thread(ref)
    rig.pass(1_000)
    assertEquals(emptyList(), rig.visits(), "a touch is not a visit")
    rig.screenOn(warm)
    rig.pass(1_000)
    assertEquals(listOf<String?>(ref.threadId.value), rig.visits())
  }

  @Test
  fun aColdOpenOfAnUnreadThreadIsVisitedOnce() = runTest {
    val rig = paired()
    rig.screen(rig.ref(1))
    rig.pass(1_000)
    assertEquals(listOf<String?>(rig.ref(1).threadId.value), rig.visits())
  }

  @Test
  fun afterPairingAgainNoRowOfTheOldGrantIsListed() = runTest {
    val rig = paired()
    rig.pass(1_000)
    assertTrue(rig.core.threads.value.rows.all { it.environmentLabel == FakeWorld.LABEL })
    rig.world.label = "Renamed host"
    rig.pair()
    val seen = ArrayList<List<ThreadListRow>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it.rows } }
    rig.pass(2_000)
    assertEquals(emptyList(), seen.flatten().filter { it.environmentLabel == FakeWorld.LABEL }.map { it.title }, "a row of the old grant after the pairing returned")
    assertEquals(FakeWorld.TITLES.toSet(), rig.core.threads.value.rows.map { it.title }.toSet())
    assertTrue(rig.core.threads.value.rows.all { it.environmentLabel == "Renamed host" })
  }

  @Test
  fun aHostThatIsStillStartingSaysSoAndAPairedClientRidesOutItsRestart() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.host.startingUp = true
    val refused = assertIs<PairResult.Failed>(rig.core.pair(FakeWorld.PAIRING_LINK))
    assertEquals("The host is still starting. Try again in a moment.", refused.message)
    rig.host.startingUp = false
    rig.pair()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })

    rig.host.startingUp = true
    rig.host.killAll()
    rig.pass(10_000)
    assertTrue(rig.core.environments.value.none { it.link == LinkStatus.NeedsPairing })
    rig.host.startingUp = false
    rig.pass(60_000)
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
  }

  @Test
  fun aListOfTheOldGrantThatIsStillOnItsWayWhenTheHostIsReplacedIsNeverPublished() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.world.label = "Renamed host"
    rig.registry.holding = true
    val pairing = async { rig.core.pair(FakeWorld.PAIRING_LINK) }
    rig.host.killAll()
    rig.pass(1_000)
    rig.registry.release()
    rig.settle()
    assertIs<PairResult.Paired>(pairing.await())
    val seen = ArrayList<List<ThreadListRow>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect { seen += it.rows } }
    rig.pass(2_000)
    assertEquals(emptyList(), seen.flatten().filter { it.environmentLabel == FakeWorld.LABEL }.map { it.title })
  }

  @Test
  fun aBlockedVaultDelaysNeitherTheListNorReady() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    val core = rig.start()
    rig.pass(1_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(FakeWorld.TITLES.toSet(), core.threads.value.rows.map { it.title }.toSet())
    assertEquals(0, rig.openConnections(), "no connection before the vault can give a credential")
    rig.vault.warming?.complete(Unit)
    rig.pass(1_000)
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
  }

  @Test
  fun aVaultReadThatThrowsIsRetriedAndNeverAsksToPairAgain() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.failReads = true
    val core = rig.start()
    rig.pass(5_000)
    assertTrue(core.environments.value.none { it.link == LinkStatus.NeedsPairing }, "a vault that cannot read yet asks to pair again: ${core.environments.value.map { it.link }}")
    rig.vault.failReads = false
    rig.pass(60_000)
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
  }

  @Test
  fun theFirstReadyAlreadyHasTheStoredRows() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    rig.registry.holding = true
    val core = rig.start()
    var rowsAtReady: Int? = null
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      core.startup.collect { if (it is Startup.Ready && rowsAtReady == null) rowsAtReady = core.threads.value.rows.size }
    }
    rig.registry.release()
    rig.pass(1_000)
    assertEquals(FakeWorld.TITLES.size, rowsAtReady)
  }

  @Test
  fun aResetWhileTheVaultWarmsLeavesNoLateCleanupOnTheClosedStore() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    withConnection(rig.temp.paths.user) { it.prepare("INSERT INTO orphan_credentials(credential) VALUES ('abandoned')").use { statement -> statement.step() } }
    rig.vault.warming = CompletableDeferred()
    val core = rig.start()
    rig.pass(1_000)
    core.reset()
    rig.pass(1_000)
    rig.vault.warming?.complete(Unit)
    rig.pass(1_000)
    rig.assertQuiet()
  }

  @Test
  fun anOldAppCommandImportedOnALaterStartReachesTheOutboxOfAHostAlreadyPaired() = runTest {
    val rig = CoreRig(this)
    val payload = """{"type":"message.dispatch","commandId":"c-old","threadId":"t1","messageId":"m-old","text":"hi","attachments":[],"dispatchMode":{"type":"start_immediately"},"deliveryIntent":"auto"}"""
    OldDatabase.write(rig.temp.paths.legacy, 2) { command("c-old", "message.dispatch", "m-old", payload, "Queued", 20, 0, null, env = FakeWorld.ENVIRONMENT) }
    val lock = BundledSQLiteDriver().open(rig.temp.paths.legacy)
    lock.execSQL("BEGIN EXCLUSIVE")
    lock.execSQL("UPDATE outbox SET attempts = 0")
    rig.start()
    rig.pair()
    rig.pass(1_000)
    lock.execSQL("ROLLBACK")
    lock.close()
    rig.restart()
    rig.pass(1_000)
    val engine = (rig.core as Registry).engines.single()
    assertEquals(listOf("c-old"), engine.receipts.value.keys.map { it.value })
  }

  @Test
  fun aHostWhoseListReadFailsDoesNotHoldUpReady() = runTest {
    val rig = paired()
    rig.pass(1_000)
    rig.kill()
    rig.vault.warming = CompletableDeferred()
    rig.driver.failStatement = { sql -> if (sql.startsWith("SELECT basis, state FROM shell_cache")) IllegalStateException("list read failed") else null }
    val core = rig.start()
    rig.pass(1_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertNull(rig.driver.failStatement, "the failure was injected")
  }

  @Test
  fun aBackgroundThatLandsWhileAHostIsPairedLeavesItBehind() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.driver.afterCommit = { _, writes -> if (writes.any { it.startsWith("INSERT INTO registrations") }) rig.core.lifecycle(AppLifecycle.Background) }
    rig.pair()
    rig.pass(rig.bounds.backgroundGraceMs + 5_000)
    assertEquals(0, rig.openConnections(), "a host installed while the app was behind is behind too")
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass(1_000)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun aBackgroundThatLandsWhileAHostIsInstalledAtStartLeavesItBehind() = runTest {
    val rig = paired()
    rig.kill()
    rig.registry.holding = true
    val core = rig.start()
    core.lifecycle(AppLifecycle.Background)
    rig.registry.release()
    rig.pass(rig.bounds.backgroundGraceMs + 5_000)
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(0, rig.openConnections(), "a host installed while the app was behind is behind too")
    core.lifecycle(AppLifecycle.Foreground)
    rig.pass(1_000)
    assertEquals(1, rig.openConnections())
  }

  @Test
  fun aCacheMissingATableIsRebuiltAndTheHostsAndDraftsStay() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Keep this")
    rig.kill()
    withConnection(rig.temp.paths.cache) { it.execSQL("DROP TABLE thread_meta") }
    val core = rig.start()
    rig.pass()
    assertEquals(Startup.Ready(null), core.startup.value)
    assertEquals(listOf(env), core.environments.value.map { it.id })
    val screen = rig.screen(ref)
    rig.pass()
    assertEquals("Keep this", screen.field)
    screen.leave()
  }

  @Test
  fun aStartThatCouldNotOpenUserDataRetriesWithoutLosingAnything() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Keep this")
    rig.kill()
    rig.driver.failStatement = { sql -> if (sql == "PRAGMA synchronous=FULL") IllegalStateException("the disk is busy") else null }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    val retrying = async { core.retry() }
    rig.pass()
    retrying.await()
    assertEquals(Startup.Ready(null), core.startup.value)
    assertEquals(listOf(env), core.environments.value.map { it.id })
    assertEquals("Keep this", rig.stored(ref).first?.text)
  }

  @Test
  fun resetFromFailedLeavesNoDatabaseNoVaultEntryAndNoLegacyFile() = runTest {
    val rig = paired()
    rig.kill()
    assertTrue(rig.vault.secrets.isNotEmpty())
    val legacy = MemoryLegacySecrets()
    rig.legacy = legacy
    File(rig.temp.paths.legacy).writeText("not a database")
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertIs<Startup.Failed>(core.startup.value)
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertTrue(legacy.discarded)
    assertFalse(File(rig.temp.paths.legacy).exists())
    assertEquals(emptyList(), core.environments.value)
    assertEquals(emptyList(), core.threads.value.rows)
  }

  @Test
  fun aResetThatCannotFinishSaysSoOnTheRecoveryScreenAndTheNextOneFinishes() = runTest {
    val rig = paired()
    rig.kill()
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    rig.vault.failClears = true
    val failing = async { runCatching { core.reset() } }
    rig.pass()
    assertTrue(failing.await().isSuccess, "a reset reports through startup, never by throwing into the screen")
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)

    rig.vault.failClears = false
    rig.driver.failStatement = null
    val retried = async { core.reset() }
    rig.pass()
    retried.await()
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertEquals(emptyList(), core.environments.value)
  }

  @Test
  fun aDatabaseTheFileSystemKeptIsAnIncompleteResetNotAFreshStart() = runTest {
    val rig = paired()
    rig.kill()
    File(rig.temp.paths.legacy).writeText("not a database")
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    rig.files = DatabaseFiles {}
    val core = rig.start()
    rig.settle()
    rig.driver.failStatement = null
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    assertTrue(File(rig.temp.paths.legacy).exists())
  }

  @Test
  fun aResetThatCouldNotRemoveTheOldDatabaseKeepsUserDataSoARestartNeverImportsItAgain() = runTest {
    val rig = paired()
    OldDatabase.write(rig.temp.paths.legacy, 2) { host("e-old", "Old desk", "https://old.example", 11) }
    val legacyPath = rig.temp.paths.legacy
    rig.files = DatabaseFiles { path -> if (path != legacyPath) JvmDatabaseFiles.delete(path) }
    val core = rig.restart()
    rig.pass()
    assertEquals(listOf(env), core.environments.value.map { it.id })
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    assertFalse(EnvironmentId("e-old") in restarted.environments.value.map { it.id }, "a reset killed after it failed must not bring the old app's hosts back")
  }

  @Test
  fun aResetKilledAfterTheSecretsWentFinishesAtTheNextStart() = runTest {
    val rig = paired()
    val userPath = rig.temp.paths.user
    rig.files = DatabaseFiles { path -> if (path != userPath) JvmDatabaseFiles.delete(path) }
    val core = rig.restart()
    rig.pass()
    assertEquals(listOf(env), core.environments.value.map { it.id })
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    assertEquals(emptyMap(), rig.vault.secrets, "the kill came after the secrets were gone")
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    assertEquals(emptyList(), restarted.environments.value, "the reset the user asked for is finished, not left half done")
    assertEquals(emptyList(), restarted.threads.value.rows)
  }

  @Test
  fun aResetFromTheRecoveryScreenKilledBeforeUserDataWentFinishesAtTheNextStart() = runTest {
    val rig = paired()
    rig.storeDraft(rig.ref(1), "please erase")
    rig.kill()
    val userPath = rig.temp.paths.user
    rig.files = DatabaseFiles { path -> if (path != userPath) JvmDatabaseFiles.delete(path) }
    rig.driver.failStatement = { IllegalStateException("the disk is unreadable") }
    val core = rig.start()
    rig.settle()
    assertEquals(Startup.Failed(StartupFailure.StorageUnopenable), core.startup.value)
    rig.driver.failStatement = null
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    assertEquals(emptyList(), restarted.environments.value, "the reset the user asked for is finished, not left half done")
    assertNull(rig.stored(rig.ref(1)).first, "the draft the user asked to erase is gone")
  }

  @Test
  fun aResetThatLeftOnlyTheCacheNeverShowsItsTitlesToTheNextPairing() = runTest {
    val rig = paired()
    assertEquals(FakeWorld.TITLES.toSet(), rig.core.threads.value.rows.map { it.title }.toSet())
    val cachePath = rig.temp.paths.cache
    rig.files = DatabaseFiles { path -> if (path != cachePath) JvmDatabaseFiles.delete(path) }
    val core = rig.restart()
    rig.pass()
    val resetting = async { core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value)
    rig.files = JvmDatabaseFiles
    val restarted = rig.restart()
    rig.pass()
    assertIs<Startup.Ready>(restarted.startup.value)
    rig.host.refuseUpgrades = 503
    rig.pair()
    rig.pass()
    assertEquals(emptyList(), restarted.threads.value.rows.map { it.title }, "titles the user asked to erase stay erased")
  }

  @Test
  fun aResetWhoseStartCannotBeMarkedStillErasesEverything() = runTest {
    val rig = paired()
    File(rig.temp.paths.resetStarted).mkdirs()
    val reported = rig.errors.size
    val resetting = async { rig.core.reset() }
    rig.pass()
    resetting.await()
    assertIs<Startup.Ready>(rig.core.startup.value)
    assertEquals(emptyList(), rig.core.environments.value)
    assertEquals(emptyMap(), rig.vault.secrets)
    assertTrue(rig.errors.size > reported, "the mark that could not be written is reported")
  }

  @Test
  fun aResetWhoseVaultRefusesStillClosesBothDatabases() = runTest {
    val rig = paired()
    rig.vault.failClears = true
    val resetting = async { rig.core.reset() }
    rig.pass()
    resetting.await()
    assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), rig.core.startup.value)
    for (name in listOf("user.db", "cache.db")) assertEquals(rig.driver.opens[name] ?: 0, rig.driver.closes[name] ?: 0, "$name connections left open")
  }

  @Test
  fun aSecretFileTheResetCouldNotRemoveIsAnIncompleteReset() = runTest {
    for (kept in listOf("vault", "legacy")) {
      val rig = paired()
      val file = File(rig.temp.dir, "$kept.bin").apply { writeText("sealed") }
      val legacy = MemoryLegacySecrets()
      if (kept == "vault") rig.vault.keptFiles = listOf(file.path) else legacy.keptFiles = listOf(file.path)
      rig.legacy = legacy
      val core = rig.restart()
      rig.pass()
      val resetting = async { core.reset() }
      rig.pass()
      resetting.await()
      assertEquals(Startup.Failed(StartupFailure.ResetIncomplete), core.startup.value, kept)
      rig.kill()
    }
  }
}
