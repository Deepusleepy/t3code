package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ThreadStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.runTest

/**
 * Everything [FakeWorld] sends in the scenarios the T3Core tests and the benchmark drive reaches the
 * strict codecs and the reducers without a fault: fresh snapshots, replay after a restart, token
 * deltas, a stop, requests and their answers. A fake the client could not read would test nothing.
 */
class FakeWorldShapeTest {
  @Test
  fun everyValueTheFakeHostSendsIsReadWithoutAFault() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass(1_000)
    val screens = (0 until FakeWorld.TITLES.size).map { rig.screen(rig.ref(it)) }
    rig.pass(1_000)
    for (screen in screens) screen.assertStatus(ThreadStatus.Current)
    assertEquals(FakeWorld.LONG_ROWS, rig.world.itemCount(rig.ref(0).threadId.value))
    screens[1].type("Reply in full")
    screens[1].send()
    screens[2].type("Stop halfway")
    screens[2].send()
    rig.pass(100)
    val stop = assertNotNull(screens[2].model.stop)
    assertNotNull(screens[2].handle.act(ThreadAction.Stop(stop)))
    rig.pass(30_000)
    assertEquals(null, screens[2].model.stop)
    rig.world.ask(rig.ref(3).threadId.value, listOf("rq-waiting" to null, "rq-deploy" to "Deploy to staging?"))
    rig.pass(1_000)
    val card = screens[3].model.requests.filterIsInstance<ApprovalCard>().single()
    assertNotNull(screens[3].handle.act(ThreadAction.Respond(card.choices.first())))
    rig.pass(1_000)
    for (screen in screens) screen.leave()
    rig.pass(1_000)
    rig.restart()
    rig.world.ask(rig.ref(4).threadId.value, listOf("rq-later" to "Run the tests?"))
    val again = (0 until FakeWorld.TITLES.size).map { rig.screen(rig.ref(it)) }
    rig.pass(5_000)
    for (screen in again) screen.assertStatus(ThreadStatus.Current)
    rig.assertQuiet()
  }
}
