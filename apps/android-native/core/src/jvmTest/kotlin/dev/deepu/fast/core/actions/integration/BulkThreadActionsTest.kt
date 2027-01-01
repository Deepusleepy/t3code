package dev.deepu.fast.core.actions.integration

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.actions.*
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.paired
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest

class BulkThreadActionsTest {
  @Test fun earlierUndoRestoresPinAndActiveOrderWithOriginalUnsettledTime() = runTest {
    val rig = paired()
    val first = rig.ref(2)
    val last = rig.ref(1)
    val thread = first.threadId.value
    rig.world.elsewhere(thread, "thread.unsettle")
    rig.world.elsewhere(thread, "thread.active.reorder", "orderKey" to "ck")
    rig.world.elsewhere(thread, "thread.pin", "orderKey" to "gk")
    rig.pass()
    val before = assertNotNull(rig.core.choices(first)).row
    assertTrue(before.unsettledAt.isPresent)
    val bulk = BulkThreadActions(rig.core)
    val result = bulk.run(listOf(first, last), ThreadCommand.Settle)
    assertEquals(last, rig.core.actions.value.done?.ref)
    assertEquals(setOf(first, last), bulk.undo(result).succeeded)
    val restored = assertNotNull(rig.core.choices(first)).row
    assertEquals("gk", restored.pinOrderKey)
    assertEquals("ck", restored.activeOrderKey)
    assertEquals(before.unsettledAt, restored.unsettledAt)
    rig.assertQuiet()
  }

  @Test fun earlierUndoRejectsRemoteRepinAfterValidationBeforeDelivery() = runTest {
    val rig = paired()
    val first = rig.ref(2)
    val last = rig.ref(1)
    val bulk = BulkThreadActions(rig.core)
    val result = bulk.run(listOf(first, last), ThreadCommand.Pin)
    assertEquals(last, rig.core.actions.value.done?.ref)
    val original = assertNotNull(rig.core.choices(first)).row.pinnedAt
    rig.disk.holding = true
    val undo = async { bulk.undo(result) }
    rig.settle()
    assertEquals(ActionPhase.Sending, rig.core.actions.value.actions.single { it.ref == first }.phase)
    rig.world.elsewhere(first.threadId.value, "thread.unpin")
    rig.world.elsewhere(first.threadId.value, "thread.pin", "orderKey" to "zz")
    rig.pass()
    val remote = assertNotNull(rig.core.shell(first.environmentId)?.value?.state?.threads?.get(first.threadId.value))
    assertNotEquals(original, remote.pinnedAt)
    rig.disk.release()
    assertEquals(setOf(first), undo.await().failed.keys)
    assertEquals(ActionPhase.Failed(ActionFailure.MovedOn, null), rig.core.actions.value.actions.single().phase)
    assertEquals("zz", rig.core.choices(first)?.row?.pinOrderKey)
    assertEquals(1, rig.sent().count { it == "thread.unpin" })
    rig.assertQuiet()
  }

  @Test fun cancellingArchiveUndoClosesTheSharedHandle() = runTest {
    val rig = paired()
    var opened = 0
    var closed = 0
    val bulk = BulkThreadActions(object : T3Core by rig.core {
      override fun archived(environment: EnvironmentId): ArchivedHandle {
        opened++
        val handle = rig.core.archived(environment)
        return object : ArchivedHandle by handle {
          override fun close() {
            closed++
            handle.close()
          }
        }
      }
    })
    val result = bulk.run(listOf(rig.ref(1), rig.ref(2)), ThreadCommand.Archive)
    val undo = async { bulk.undo(result) }
    rig.settle()
    assertEquals(1, opened)
    assertEquals(0, closed)
    undo.cancelAndJoin()
    assertEquals(1, closed)
    rig.assertQuiet()
  }
}
