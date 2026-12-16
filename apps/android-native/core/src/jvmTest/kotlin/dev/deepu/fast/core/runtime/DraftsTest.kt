package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class DraftsTest {
  private suspend fun TestScope.paired(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    return rig
  }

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
}
