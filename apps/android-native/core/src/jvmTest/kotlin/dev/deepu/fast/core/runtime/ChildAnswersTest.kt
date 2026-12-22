package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChildKind
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Refusal
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class ChildAnswersTest {
  private suspend fun TestScope.asking(requests: List<String> = listOf("rq-child")): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.world.nest(rig.child.threadId.value, rig.parent.threadId.value)
    rig.world.ask(rig.child.threadId.value, requests.map { it to "Run ls?" })
    rig.pass(1_000)
    return rig
  }

  private val CoreRig.parent: ThreadRef
    get() = ref(2)

  private val CoreRig.child: ThreadRef
    get() = ref(3)

  private fun CoreRig.requests(): ChildRequests = assertNotNull(core.childRequests(parent, AskingChild(child, "Child", ChildKind.Subagent, ChildAsk.Approval)))

  private fun ChildRequests.card() = assertIs<ApprovalCard>(model.value.requests.single())

  private fun ChildRequests.allow() = respond(card().choices.first())

  private fun CoreRig.said(): List<Triple<ChoiceKind?, OperationPhase, Refusal?>> =
    core.childAnswers.value.filter { it.needsSaying }.map { Triple((it.operation.decision as? DecisionSummary.Respond)?.choice, it.operation.phase, it.operation.refusal) }

  private fun CoreRig.loseTheReply(tap: () -> Unit) {
    host.onClientWrite = { if ("runtime-request.respond" in it) host.killAll() }
    tap()
    pass(100)
    host.onClientWrite = null
  }

  private fun CoreRig.failSaves() {
    driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("INSERT INTO outbox(") } }
  }

  private fun CoreRig.responses(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }

  @Test
  fun anOpenParentShowsItsChildsRequestWhileHomeIsHidden() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.world.nest(rig.child.threadId.value, rig.parent.threadId.value)
    val parent = rig.screen(rig.parent)
    rig.pass(1_000)
    fun asked() = parent.models.last().header.family.asking.map { it.ref to it.ask }
    assertEquals(emptyList(), asked())
    rig.world.ask(rig.child.threadId.value, listOf("rq-child" to "Run ls?"))
    rig.pass(1_000)
    assertEquals(listOf(rig.child to ChildAsk.Approval), asked())
    val requests = rig.requests()
    rig.pass(1_000)
    requests.allow()
    rig.pass(1_000)
    assertEquals(emptyList(), asked())
    rig.assertQuiet()
  }

  @Test
  fun answeringFromTheParentLeavesTheChildsDraftWithItsOwnScreenAndNothingToSay() = runTest {
    val rig = asking()
    val own = rig.screen(rig.child)
    rig.pass(1_000)
    val requests = rig.requests()
    rig.pass(1_000)
    requests.allow()
    requests.close()
    rig.pass(1_000)
    assertEquals(listOf<String?>("rq-child"), rig.responses())
    assertEquals(emptyList(), rig.core.childAnswers.value)
    own.type("Still mine")
    assertTrue(own.send())
    rig.pass(1_000)
    assertEquals(listOf("Still mine"), rig.world.ledger.texts())
    rig.assertQuiet()
  }

  @Test
  fun anAnswerLostWithTheConnectionIsSaidAfterTheCardClosesAndCanBeSentAgain() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    rig.host.onClientWrite = { if ("runtime-request.respond" in it) rig.host.killAll() }
    requests.allow()
    requests.close()
    rig.pass(100)
    rig.host.onClientWrite = null
    rig.pass(30_000)
    val lost = rig.core.childAnswers.value.single()
    assertEquals(rig.parent to rig.child, lost.parent to lost.child.ref)
    assertEquals(true to OperationPhase.NoReply, lost.needsSaying to lost.operation.phase)
    rig.core.retryAnswer(lost)
    rig.pass(5_000)
    assertEquals(listOf<String?>("rq-child"), rig.responses())
    assertEquals(emptyList(), rig.core.childAnswers.value)
    rig.assertQuiet()
  }

  @Test
  fun theSameChoiceTappedAgainAfterARefusalGoesThroughAndLeavesNothingToSay() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    rig.world.refuseOnce("rq-child")
    requests.allow()
    rig.pass(1_000)
    assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.Rejected, null)), rig.said())
    requests.allow()
    rig.pass(1_000)
    assertEquals(listOf<String?>("rq-child"), rig.responses())
    assertEquals(emptyList(), rig.core.childAnswers.value)
    rig.assertQuiet()
  }

  @Test
  fun tryAgainOnAnAnswerGivenOnTheChildsOwnScreenSaysWhatBecameOfIt() = runTest {
    val rig = asking()
    val own = rig.screen(rig.child)
    val requests = rig.requests()
    rig.pass(1_000)
    rig.world.refuseOnce("rq-child")
    own.handle.act(ThreadAction.Respond(requests.card().choices.first()))
    rig.pass(1_000)
    rig.world.resolveUnseen("rq-child")
    requests.retry(assertNotNull(requests.card().operation))
    rig.pass(5_000)
    assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.Over, null)), rig.said())
    rig.assertQuiet()
  }

  @Test
  fun anotherChoiceTappedWhileTheFirstIsOnItsWayTakesNoCreditForIt() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    val choices = requests.card().choices
    requests.respond(choices.first())
    requests.respond(choices.last())
    rig.pass(20_000)
    assertEquals(listOf<String?>("accept"), rig.world.ledger.committed.values.map { it.string("decision") })
    assertEquals(listOf(Triple(ChoiceKind.Decline, OperationPhase.Refused, Refusal.EarlierAnswer)), rig.said())
    rig.assertQuiet()
  }

  @Test
  fun anAnswerWithNoReceiptInTimeIsUnconfirmedUntilALateOneCorrectsIt() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    rig.disk.holding = true
    requests.allow()
    rig.pass(15_000)
    assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.NoReply, null)), rig.said())
    rig.disk.release()
    rig.pass(1_000)
    assertEquals(listOf<String?>("rq-child"), rig.responses())
    assertEquals(emptyList(), rig.core.childAnswers.value)
    rig.assertQuiet()
  }

  @Test
  fun aSecondTapWhileTheFirstFailsToSaveStillSaysItCouldNotBeSaved() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    rig.failSaves()
    requests.allow()
    requests.allow()
    rig.pass(20_000)
    assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.Refused, Refusal.Storage)), rig.said())
  }

  @Test
  fun noUnseenAnswerIsPushedOutByNewerOnes() = runTest {
    val asked = (1..12).map { "rq-$it" }
    val rig = asking(asked)
    val requests = rig.requests()
    rig.pass(1_000)
    rig.failSaves()
    for (card in requests.model.value.requests) requests.respond(assertIs<ApprovalCard>(card).choices.first())
    rig.pass(1_000)
    assertEquals(asked.size, rig.said().size)
  }

  @Test
  fun anAnswerOnAHostThatIsForgottenOrPairedAgainStaysUnconfirmedUntilDismissed() = runTest {
    for (paired in listOf(true, false)) {
      val rig = asking()
      val requests = rig.requests()
      rig.pass(1_000)
      rig.loseTheReply { requests.allow() }
      if (paired) rig.pair() else rig.core.forget(rig.child.environmentId)
      rig.pass(1_000)
      assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.NoReply, null)), rig.said(), "paired again: $paired")
      val line = rig.core.childAnswers.value.single()
      assertFalse(line.operation.canRetry)
      rig.core.dismissAnswer(line)
      rig.pass(1_000)
      assertEquals(emptyList(), rig.core.childAnswers.value)
      rig.kill()
    }
  }

  @Test
  fun anAnswerStopsBeingCheckedOnceItsChildCanNoLongerBeRead() = runTest {
    val rig = asking()
    val requests = rig.requests()
    rig.pass(1_000)
    rig.world.revokeRead(rig.child.threadId.value)
    rig.loseTheReply { requests.allow() }
    requests.close()
    rig.pass(30_000)
    assertEquals(listOf(Triple(ChoiceKind.AllowOnce, OperationPhase.NoReply, null)), rig.said())
    val line = rig.core.childAnswers.value.single()
    assertFalse(line.operation.canRetry)
    rig.core.dismissAnswer(line)
    rig.pass(1_000)
    assertEquals(emptyList(), rig.core.childAnswers.value)
    rig.assertQuiet()
  }
}
