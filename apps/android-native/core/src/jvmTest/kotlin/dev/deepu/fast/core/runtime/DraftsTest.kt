package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DraftsTest {
  private fun CoreRig.assertStoredAfterKill(ref: ThreadRef, draft: String?, outbox: List<String>) {
    kill()
    val (stored, sent) = stored(ref)
    assertEquals(draft, stored?.text?.takeIf { it.isNotEmpty() }, "the stored draft right after the submit transaction")
    assertEquals(outbox, sent, "the outbox right after the submit transaction")
  }

  private fun CoreRig.assertFieldAfterRestart(ref: ThreadRef, field: String) {
    start()
    val screen = screen(ref)
    pass()
    assertEquals(field, screen.field)
  }

  @Test
  fun aSendThatFailsAfterARefusedSaveIsSavedWhileTheEditorStaysOpen() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Don't lose me")
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO drafts(env, thread, revision, text) ")) IllegalStateException("disk full") else null }
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals(listOf("disk full"), rig.errors.map { it.message })
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO outbox(")) IllegalStateException("disk full again") else null }
    assertTrue(screen.send())
    rig.settle()
    assertEquals("Don't lose me", screen.field)
    assertEquals(listOf(Refusal.Storage), screen.model.operations.filter { it.phase == OperationPhase.Refused }.map { it.refusal })
    rig.pass(rig.bounds.draftSaveMs * 12)
    assertEquals("Don't lose me", rig.stored(ref).first?.text, "saved with the editor still open")
    rig.assertStoredAfterKill(ref, "Don't lose me", emptyList())
  }

  @Test
  fun aMessageLongerThanAHostTakesStaysInTheComposerUntilItIsShortened() = runTest {
    val rig = paired()
    val screen = rig.screen(rig.ref(2))
    rig.pass()
    screen.type("a".repeat(120_001))
    assertFalse(screen.send())
    assertEquals(120_001, screen.field.length)
    screen.type("a".repeat(120_000))
    assertTrue(screen.send())
  }

  @Test
  fun aClaimWhileARefusedRetryIsOnDiskBuysNoSecondRetry() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    val draftWrite = "INSERT INTO drafts(env, thread, revision, text) "
    var refused = 0
    val refuseDraftWrites: (String) -> Throwable? = { sql -> if (sql.startsWith(draftWrite)) IllegalStateException("disk full").also { refused++ } else null }
    val attempts = { refused + rig.driver.stepped.count { (file, sql) -> file.startsWith("user") && sql.startsWith(draftWrite) } }
    fun periods(count: Int) =
      repeat(count) {
        if (rig.driver.failStatement == null) rig.driver.failStatement = refuseDraftWrites
        rig.pass(rig.bounds.draftSaveMs)
      }
    screen.type("Don't lose me")
    periods(2)
    assertEquals(1, attempts())
    screen.claiming = false
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO outbox(")) IllegalStateException("outbox full") else null }
    assertTrue(screen.send())
    rig.settle()
    assertEquals(listOf(Refusal.Storage), screen.model.operations.filter { it.phase == OperationPhase.Refused }.map { it.refusal })
    rig.disk.holding = true
    periods(2)
    screen.claimNow()
    assertEquals("Don't lose me", screen.field)
    periods(2)
    rig.disk.release()
    periods(40)
    assertEquals(2, attempts(), "a returned send buys one retry, and a claim that changed nothing buys none")
  }

  @Test
  fun aSendSubmittedWhileASaveFellDueLeavesTheNextKeystrokeToTheTimer() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("One")
    rig.owners.holding = true
    assertTrue(screen.send())
    rig.pass(rig.bounds.draftSaveMs * 2)
    rig.owners.release()
    rig.settle()
    assertEquals(listOf("One"), rig.stored(ref).second)
    val before = rig.driver.stepped.size
    screen.type("Two")
    rig.settle()
    val draftWrites = { rig.driver.stepped.drop(before).filter { (file, sql) -> file.startsWith("user") && sql.startsWith("INSERT INTO drafts(") } }
    assertEquals(emptyList(), draftWrites(), "a keystroke waits for the save period")
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals(1, draftWrites().size)
    assertEquals("Two", rig.stored(ref).first?.text)
  }

  @Test
  fun aSendRefusedAfterTheLastHandleClosedIsInTheStoredDraft() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Keep this")
    rig.owners.holding = true
    assertTrue(screen.send())
    rig.settle()
    screen.leave()
    rig.settle()
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO outbox(")) IllegalStateException("disk full") else null }
    rig.owners.release()
    rig.settle()
    assertEquals("Keep this", rig.stored(ref).first?.text)
    assertEquals(emptyList(), rig.stored(ref).second)
  }

  @Test
  fun aSendTappedBeforeTheStoredDraftLoadedKeepsThatDraftAcrossARestart() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    rig.registry.holding = true
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Ship it")
    assertTrue(screen.send())
    rig.freezeAfterSubmit()
    rig.registry.release()
    rig.settle()
    rig.assertStoredAfterKill(ref, "Stored plan", listOf("Ship it"))
    rig.assertFieldAfterRestart(ref, "Stored plan")
  }

  @Test
  fun aSendOfTheFieldAfterTheLoadButBeforeTheStoredDraftWasClaimedKeepsThatDraft() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    val screen = rig.screen(ref)
    screen.claiming = false
    rig.pass()
    assertEquals(1, screen.handle.unclaimed.value)
    screen.type("Ship it")
    rig.freezeAfterSubmit()
    assertTrue(screen.send())
    rig.settle()
    rig.assertStoredAfterKill(ref, "Stored plan", listOf("Ship it"))
    rig.assertFieldAfterRestart(ref, "Stored plan")
  }

  @Test
  fun aReturnedSendStillWaitingToBeClaimedStaysInTheDraftOfTheNextSend() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    screen.claiming = false
    rig.pass()
    screen.type("First try")
    rig.driver.failStatement = { sql -> if (sql.startsWith("INSERT INTO outbox(")) IllegalStateException("disk full") else null }
    assertTrue(screen.send())
    rig.settle()
    assertEquals(1, screen.handle.unclaimed.value)
    screen.type("Second")
    rig.freezeAfterSubmit()
    assertTrue(screen.send())
    rig.settle()
    rig.assertStoredAfterKill(ref, "First try", listOf("Second"))
    rig.assertFieldAfterRestart(ref, "First try")
  }

  @Test
  fun aSecondReservationBehindTheFirstIsTheDraftWhileTheFirstIsSubmitted() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.registry.holding = true
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("One")
    assertTrue(screen.send())
    screen.type("Two")
    assertTrue(screen.send())
    rig.freezeAfterSubmit()
    rig.registry.release()
    rig.settle()
    rig.assertStoredAfterKill(ref, "Two", listOf("One"))
    rig.assertFieldAfterRestart(ref, "Two")
  }

  @Test
  fun aSaveThatFallsDueWhileTheSubmitIsInFlightWaitsForIt() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("One")
    rig.owners.holding = true
    assertTrue(screen.send())
    rig.settle()
    screen.type("Typed after the tap")
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals(emptyList(), rig.stored(ref).second)
    rig.freezeAfterSubmit()
    rig.owners.release()
    rig.settle()
    rig.assertStoredAfterKill(ref, null, listOf("One"))
  }

  @Test
  fun textTypedAfterTheTapIsSavedOnceTheSubmitIsDone() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("One")
    rig.owners.holding = true
    assertTrue(screen.send())
    rig.settle()
    screen.type("Typed after the tap")
    rig.pass(rig.bounds.draftSaveMs * 2)
    rig.owners.release()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Typed after the tap", rig.stored(ref).first?.text)
    assertEquals(listOf("One"), rig.world.ledger.texts())
  }

  @Test
  fun aDraftReadThatFailsReturnsTheSendAndLoadsOnTheNextTry() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    rig.registry.holding = true
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Ship it")
    assertTrue(screen.send())
    rig.driver.failStatement = { sql -> if (sql.contains("FROM drafts")) IllegalStateException("read failed") else null }
    rig.registry.release()
    rig.settle()
    assertEquals("Ship it", screen.field, "the send came back to the field")
    assertEquals(emptyList(), rig.stored(ref).second)
    assertEquals(listOf("read failed"), rig.errors.map { it.message })
    val refused = screen.model.operations.filter { it.phase == OperationPhase.Refused }
    assertEquals(screen.sent.map { it to Refusal.Storage }, refused.map { it.id to it.refusal }, "the send the read failure returned says why")
    assertTrue(screen.send())
    rig.settle()
    assertEquals("Stored plan", screen.field, "the next send loaded the stored draft and left it in the field")
    assertEquals("Stored plan" to listOf("Ship it"), rig.stored(ref).let { it.first?.text to it.second })
  }

  @Test
  fun pressingAndReleasingARowWithAStoredDraftWritesNothing() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    val before = rig.driver.stepped.size
    val screen = rig.screen(ref)
    rig.pass()
    assertEquals("Stored plan", screen.field)
    screen.leave()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals(emptyList(), rig.driver.stepped.drop(before).filter { (file, sql) -> file.startsWith("user") && sql.contains("drafts") && !sql.trimStart().startsWith("SELECT") })
  }

  @Test
  fun reopeningBeforeTheStoredDraftIsReadKeepsWhatWasTyped() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    rig.registry.holding = true
    val first = rig.screen(ref)
    rig.pass()
    first.type("Typed before the read")
    first.leave()
    val second = rig.screen(ref)
    rig.pass()
    rig.registry.release()
    rig.settle()
    assertEquals("Stored plan\n\nTyped before the read", second.field)
    second.leave()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Stored plan\n\nTyped before the read", rig.stored(ref).first?.text)
  }

  @Test
  fun aSendAFailedReadReturnedAndTheFieldClaimedSurvivesAReopenBeforeTheNextRead() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    rig.registry.holding = true
    val first = rig.screen(ref)
    rig.pass()
    first.type("Ship it")
    assertTrue(first.send())
    rig.driver.failStatement = { sql -> if (sql.contains("FROM drafts")) IllegalStateException("read failed") else null }
    rig.registry.release()
    rig.settle()
    assertEquals("Ship it", first.field)
    rig.driver.failStatement = null
    rig.registry.holding = true
    first.leave()
    val second = rig.screen(ref)
    rig.pass()
    rig.registry.release()
    rig.settle()
    assertEquals("Stored plan\n\nShip it", second.field)
  }

  @Test
  fun textTypedAfterAFailedDraftReadIsOnDiskAfterBackgroundAndProcessDeath() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    rig.driver.failStatement = { sql -> if (sql.contains("FROM drafts")) IllegalStateException("read failed") else null }
    val screen = rig.screen(ref)
    rig.pass()
    assertEquals(listOf("read failed"), rig.errors.map { it.message })
    for (word in listOf("A", " long", " thought", " typed for a minute")) {
      screen.type(screen.field + word)
      rig.pass(15_000)
    }
    rig.core.lifecycle(AppLifecycle.Background)
    rig.settle()
    rig.kill()
    assertEquals("Stored plan\n\nA long thought typed for a minute", rig.stored(ref).first?.text)
  }

  @Test
  fun textTypedWhileTheFirstDraftReadIsInFlightSurvivesThatReadFailingOnce() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    var failing = true
    rig.driver.failStatement = { sql -> if (failing && sql.contains("FROM drafts")) IllegalStateException("read failed").also { failing = false } else null }
    rig.disk.holding = true
    val screen = rig.screen(ref)
    rig.settle()
    screen.type("Typed while it loaded")
    rig.core.lifecycle(AppLifecycle.Background)
    rig.settle()
    rig.disk.release()
    rig.settle()
    assertEquals(listOf("read failed"), rig.errors.map { it.message })
    rig.kill()
    assertEquals("Stored plan\n\nTyped while it loaded", rig.stored(ref).first?.text)
  }

  @Test
  fun aDraftReadThatKeepsFailingRetriesOncePerSaveAndNeverLoops() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    rig.storeDraft(ref, "Stored plan")
    rig.restart()
    var reads = 0
    val refuseReads: (String) -> Throwable? = { sql -> if (sql.contains("FROM drafts")) IllegalStateException("read failed").also { reads++ } else null }
    rig.driver.failStatement = refuseReads
    val screen = rig.screen(ref)
    rig.pass()
    screen.type("Still typing")
    repeat(20) {
      if (rig.driver.failStatement == null) rig.driver.failStatement = refuseReads
      rig.pass(rig.bounds.draftSaveMs)
    }
    assertEquals(2, reads, "the first read and one retry when the typed text fell due")
    rig.driver.failStatement = null
    rig.core.lifecycle(AppLifecycle.Background)
    rig.settle()
    assertEquals("Stored plan\n\nStill typing", rig.stored(ref).first?.text)
  }

  @Test
  fun aSecondBindOnALiveEditorTakesItsTextOnceAndTheOldEditorChangesNothing() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val first = rig.screen(ref)
    rig.pass()
    first.type("Only once")
    val second = rig.screen(ref)
    rig.pass()
    assertEquals("Only once", second.field, "the newest bind takes the text")
    assertEquals("Only once", first.field, "the editor it replaced claims nothing")
    second.type("Only once, then more")
    first.type("A late keystroke of the old editor")
    first.leave()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Only once, then more", rig.stored(ref).first?.text)
    second.leave()
  }

  @Test
  fun aPassiveSecondHandleLeavesTheTextWhereItWasForTheNextScreen() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val first = rig.screen(ref)
    rig.pass()
    first.type("Only once")
    val probe = rig.core.thread(ref)
    rig.pass()
    assertEquals("Only once", first.field)
    first.type("Still editing")
    first.leave()
    probe.close()
    rig.pass(rig.bounds.draftSaveMs * 2)
    assertEquals("Still editing", rig.stored(ref).first?.text)
  }

  @Test
  fun continuousTypingDebouncesTrailingAndFlushesAtMaxWaitCeiling() = runTest {
    val rig = paired()
    val ref = rig.ref(2)
    val screen = rig.screen(ref)
    rig.pass()
    val before = rig.driver.stepped.size
    fun draftWrites() = rig.driver.stepped.drop(before).count { (file, sql) -> file.startsWith("user") && sql.startsWith("INSERT INTO drafts(") }
    for (step in 1..6) {
      screen.type("draft-$step")
      rig.pass(500)
    }
    assertEquals(0, draftWrites(), "continuous typing within trailing debounce should not write early")
    rig.pass(rig.bounds.draftSaveMs + 100)
    assertEquals(1, draftWrites(), "stopping typing writes once after trailing debounce")
    assertEquals("draft-6", rig.stored(ref).first?.text)

    val beforeCeiling = draftWrites()
    for (step in 1..22) {
      screen.type("long-$step")
      rig.pass(500)
    }
    assertEquals(1, draftWrites() - beforeCeiling, "continuous typing past max-wait ceiling flushes once")
    screen.leave()
  }
}
