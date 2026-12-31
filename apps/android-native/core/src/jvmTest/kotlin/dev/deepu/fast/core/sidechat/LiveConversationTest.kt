package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.runtime.paired
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LiveConversationTest {
  @Test fun failedParentKeepsIndividualStopForTheSurvivingTask() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val id = ref.threadId.value
    val screen = rig.screen(ref)
    rig.world.work(id)
    val nativeId = "native-review"
    rig.world.subagent(id, "Review", "thread-9", nativeId = nativeId)
    rig.pass()
    val item = screen.model.running.single().key
    val run = assertNotNull(screen.model.stop).run
    rig.world.background(id, "subagent", child = "thread-9", taskId = "sub-thread-9", nativeItemId = item)
    rig.world.fail(id)
    rig.pass()
    assertTrue(assertNotNull(screen.model.stop).leftBehind)
    val live = rig.core.conversation(ref, assertNotNull(screen.model.confirmedSession))
    val work = screen.model.running.single()
    assertEquals("sub-thread-9", work.key)
    assertEquals(item, work.nativeItemId)
    val expected = StopTarget.Agent(ref.threadId, "sub-thread-9", run, ThreadId("thread-9"))
    assertEquals(expected, live.stopTarget(work))
    rig.world.background(id, "subagent", child = "thread-9", taskId = "sub-thread-9")
    rig.pass()
    assertEquals(expected, live.stopTarget(screen.model.running.single()))
    rig.world.background(id, "subagent", child = "thread-9", taskId = nativeId)
    rig.pass()
    assertEquals(expected, live.stopTarget(screen.model.running.single()))
    rig.assertQuiet()
  }
}
