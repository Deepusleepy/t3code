package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChildKind
import dev.deepu.fast.core.present.OperationPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class ChildAnswersTest {
  private suspend fun TestScope.asking(): CoreRig {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.world.nest(rig.child.threadId.value, rig.parent.threadId.value)
    rig.world.ask(rig.child.threadId.value, listOf("rq-child" to "Run ls?"))
    rig.pass(1_000)
    return rig
  }

  private val CoreRig.parent: ThreadRef
    get() = ref(2)

  private val CoreRig.child: ThreadRef
    get() = ref(3)

  private fun CoreRig.requests(): ChildRequests = assertNotNull(core.childRequests(parent, AskingChild(child, "Child", ChildKind.Subagent, ChildAsk.Approval)))

  private fun ChildRequests.allow() = respond(assertIs<ApprovalCard>(model.value.requests.single()).choices.first())

  private fun CoreRig.responses(): List<String?> = world.ledger.committed.values.filter { it.string("type") == "runtime-request.respond" }.map { it.string("requestId") }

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
}
