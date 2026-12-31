package dev.deepu.fast.core.groups

import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.SettledHost
import dev.deepu.fast.core.runtime.paired
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class GroupHostsTest {
  @Test fun offlineRetryCannotCrossAPairingChange() = runTest {
    val rig = paired()
    val ref = rig.ref(0)
    val member = rig.core.groupMembers(ref).single { it.ref == ref }
    var access = rig.core.groupAccess()
    val controller = GroupWriteController(this) { access(it) }
    rig.offline()
    controller.create("Builds", listOf(member))
    rig.pass()
    val failed = controller.report.value!!
    assertEquals("Host offline", failed.failures.single().second)
    rig.host.refuseUpgrades = null
    rig.pair()
    rig.pass()
    access = rig.core.groupAccess()
    assertIs<GroupAccess.Writable>(access(ref))
    controller.retryFailed(failed)
    rig.pass()
    assertTrue(rig.sent().isEmpty())
    assertEquals("Host pairing changed. Reopen the group.", controller.report.value!!.failures.single().second)
  }

  @Test fun groupChangesWaitForOlderSettledMembers() = runTest {
    val rig = CoreRig(this)
    val host = SettledHost(rig.host, recent = 1)
    val group = JsonObject(mapOf("id" to JsonPrimitive("build"), "name" to JsonPrimitive("Builds")))
    host.put(host.row("recent", 1, "group" to group))
    host.put(host.row("older", 2, "group" to group))
    rig.start()
    rig.pair()
    rig.pass()
    val target = groupTargets(rig.core.groupMembers()).single()
    assertEquals(1, target.members.size)
    val controller = GroupWriteController(this, access = rig.core.groupAccess())
    assertFalse(controller.rename(target, "Release"))
    assertFalse(controller.dissolve(target))
    rig.pass()
    assertTrue(rig.sent().isEmpty())

    rig.core.settledDemand(2)
    assertEquals(2, rig.core.threads.value.shelf.total)
    rig.pass()
    assertTrue(controller.rename(target, "Release"))
    rig.pass()
    assertEquals(setOf("recent", "older"), controller.report.value!!.outcomes.keys.map { it.threadId.value }.toSet())
    host.put(host.row("new", null, "group" to group))
    rig.pass()
    assertTrue(controller.dissolve(target))
    rig.pass()
    assertEquals(setOf("recent", "older", "new"), controller.report.value!!.outcomes.keys.map { it.threadId.value }.toSet())
    assertEquals(5, rig.sent().size)
  }
}
