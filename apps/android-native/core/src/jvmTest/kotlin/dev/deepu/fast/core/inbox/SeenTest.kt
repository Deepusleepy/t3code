package dev.deepu.fast.core.inbox

import dev.deepu.fast.core.actions.SeenBatch
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.runtime.paired
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class SeenTest {
  @Test
  fun explicitVisitRoundTripsAndUnreadSurvivesUntilDrawn() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val result = assertIs<Attention.Result>(rig.row(ref)?.attention)
    assertNotNull(rig.core.perform(ref, ThreadCommand.MarkSeen(result)))
    rig.pass()
    assertNull(rig.row(ref)?.attention)
    assertEquals(1, rig.world.ledger.committed.values.count { it.string("type") == "thread.visit" })
    assertNotNull(rig.core.perform(ref, ThreadCommand.MarkUnread))
    rig.pass()
    assertEquals(result, rig.row(ref)?.attention)
    val screen = rig.screen(ref)
    rig.pass(1_000)
    assertNull(rig.row(ref)?.attention)
    screen.leave()
    rig.assertQuiet()
  }

  @Test
  fun aNewCompletionAndANewArrivalDuringMarkAllStayUnread() = runTest {
    val rig = paired()
    val changed = rig.ref(1)
    val fresh = rig.ref(2)
    val batch = SeenBatch(rig.core.threads.value)
    for (ref in listOf(changed, fresh)) {
      rig.world.work(ref.threadId.value)
      rig.world.complete(ref.threadId.value)
    }
    rig.pass()
    assertEquals(0, batch.send(rig.core))
    rig.pass()
    assertIs<Attention.Result>(rig.row(changed)?.attention)
    assertIs<Attention.Result>(rig.row(fresh)?.attention)
    assertNull(rig.row(rig.ref(4))?.attention)
    assertEquals(listOf(rig.ref(4).threadId.value), rig.world.ledger.committed.values.filter { it.string("type") == "thread.visit" }.map { it.string("threadId") })
    rig.assertQuiet()
  }
}
