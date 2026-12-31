package dev.deepu.fast.core.groups

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.DispatchOutcome
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class GroupWriteControllerTest {
  private val group = Group("old", "Builds")
  private val laptop = GroupMember(ThreadRef(EnvironmentId("A"), ThreadId("one")), "Tests", "Laptop", group, Owner(EnvironmentId("A"), 1))
  private val server = GroupMember(ThreadRef(EnvironmentId("B"), ThreadId("one")), "API", "Server", group.copy(name = "Older"), Owner(EnvironmentId("B"), 1))
  private val third = server.copy(ref = server.ref.copy(threadId = ThreadId("two")), title = "UI")
  private val target = GroupTarget(listOf(laptop, server, third))
  private val sent = mutableListOf<Pair<ThreadRef, String>>()

  private fun port(ref: ThreadRef, result: () -> DispatchOutcome = { DispatchOutcome.Accepted() }) =
    GroupAccess.Writable(Owner(ref.environmentId, 1), CommandPort { payload ->
      sent.add(ref to payload)
      CompletableDeferred(result())
    })

  @Test fun exactWireIncludesExplicitNullsEscapingAndPreviousGroup() {
    assertEquals(
      """{"type":"thread.group.set","commandId":"cmd","threadId":"one","group":null,"expectedGroup":{"id":"old","name":"Builds"}}""",
      GroupWrite(laptop, null, "cmd").encode(),
    )
    assertEquals(
      """{"type":"thread.group.set","commandId":"c\"","threadId":"one","group":{"id":"new","name":"A \"quote\""},"expectedGroup":null}""",
      GroupWrite(server.copy(group = null), Group("new", "A \"quote\""), "c\"").encode(),
    )
  }

  @Test fun targetsCompareByValue() {
    val same = GroupTarget(target.members.map { it.copy() })
    assertEquals(target, same)
    assertEquals(target.hashCode(), same.hashCode())
    assertNotEquals(target, GroupTarget(listOf(laptop)))
  }

  @Test fun onlyFourWritesAwaitRepliesAtOnce() = runTest {
    val members = List(12) { laptop.copy(ref = laptop.ref.copy(threadId = ThreadId("thread$it"))) }
    val replies = mutableListOf<CompletableDeferred<DispatchOutcome>>()
    val controller = GroupWriteController(this) { ref ->
      GroupAccess.Writable(Owner(ref.environmentId, 1), CommandPort { CompletableDeferred<DispatchOutcome>().also(replies::add) })
    }
    controller.dissolve(GroupTarget(members))
    runCurrent()
    for (index in members.indices) {
      assertEquals(minOf(index + 4, members.size), replies.size)
      replies[index].complete(DispatchOutcome.Accepted())
      runCurrent()
    }
    assertTrue(controller.report.value!!.outcomes.values.all { it == GroupOutcome.Succeeded })
  }

  @Test fun namesMatchTheEditorAndCannotSplitEmojiAtTheLimit() {
    assertNull(groupName(" \n\u0000"))
    assertEquals("API fixes", groupName(" API\tfixes  "))
    assertEquals("a".repeat(79), groupName("a".repeat(79) + "🚀"))
    assertFailsWith<IllegalArgumentException> { Group("a/b", "Invalid") }
  }

  @Test fun oneIdAcrossHostsThenJoinMoveAndLeaveOnlyWriteToTheThreadOwner() = runTest {
    var id = 0
    val controller = GroupWriteController(this, { "id${++id}" }) { port(it) }
    val a = laptop.copy(group = null)
    val b = server.copy(group = null)
    controller.create("  Ship  ", listOf(a, b))
    runCurrent()
    assertEquals(setOf(a.ref, b.ref), sent.map { it.first }.toSet())
    assertEquals(2, sent.map { Json.parseToJsonElement(it.second).jsonObject["commandId"] }.distinct().size)
    val created = Group("id1", "Ship")
    for ((_, payload) in sent) {
      assertEquals("""{"id":"id1","name":"Ship"}""", Json.parseToJsonElement(payload).jsonObject["group"].toString())
    }
    sent.clear()
    controller.join(b, group)
    runCurrent()
    controller.move(server, created)
    runCurrent()
    controller.leave(b.copy(group = created))
    runCurrent()
    assertEquals(listOf(b.ref, b.ref, b.ref), sent.map { it.first })
    assertEquals(listOf("null", """{"id":"old","name":"Older"}""", """{"id":"id1","name":"Ship"}"""),
      sent.map { Json.parseToJsonElement(it.second).jsonObject["expectedGroup"].toString() })
    assertEquals("null", Json.parseToJsonElement(sent.last().second).jsonObject["group"].toString())
  }

  @Test fun renamePreservesEachSnapshotAndRetriesOnlyTheUnconfirmedWrite() = runTest {
    var lost = true
    val controller = GroupWriteController(this) { ref ->
      port(ref) { if (lost && ref == server.ref) DispatchOutcome.NoReply else DispatchOutcome.Accepted() }
    }
    controller.rename(target, "  Release  ")
    runCurrent()
    val partial = controller.report.value!!
    assertEquals(2, partial.byHost.size)
    assertEquals(listOf(server to "No reply from host"), partial.failures)
    for ((ref, payload) in sent) {
      val json = Json.parseToJsonElement(payload).jsonObject
      assertEquals("Release", json.getValue("group").jsonObject.getValue("name").jsonPrimitive.content)
      assertEquals(if (ref == laptop.ref) "Builds" else "Older", json.getValue("expectedGroup").jsonObject.getValue("name").jsonPrimitive.content)
    }
    lost = false
    assertTrue(controller.retryFailed(partial))
    assertFalse(controller.retryFailed(partial))
    runCurrent()
    assertEquals(4, sent.size)
    assertEquals(sent.first { it.first == server.ref }, sent.last())
    assertTrue(controller.report.value!!.outcomes.values.all { it == GroupOutcome.Succeeded })
    assertFalse(controller.retryFailed(partial))
  }

  @Test fun dissolveStartsAllMembersBeforeRepliesAndRefusalGetsANewCommandId() = runTest {
    val first = CompletableDeferred<DispatchOutcome>()
    var retry = false
    val controller = GroupWriteController(this) { ref ->
      GroupAccess.Writable(Owner(ref.environmentId, 1), CommandPort { payload ->
        sent.add(ref to payload)
        if (ref == laptop.ref) first
        else CompletableDeferred(if (retry) DispatchOutcome.Accepted() else DispatchOutcome.Refused("Changed group"))
      })
    }
    controller.dissolve(target)
    runCurrent()
    assertEquals(3, sent.size)
    assertTrue(controller.report.value!!.inFlight)
    assertFalse(controller.rename(target, "Concurrent"))
    first.complete(DispatchOutcome.Accepted())
    runCurrent()
    val partial = controller.report.value!!
    assertEquals(listOf(server, third), partial.failures.map { it.first })
    retry = true
    controller.retryFailed(partial)
    runCurrent()
    assertEquals(5, sent.size)
    assertEquals(1, sent.count { it.first == laptop.ref })
    assertTrue(sent.all { it.second.contains("\"group\":null") })
    assertEquals(5, sent.map { Json.parseToJsonElement(it.second).jsonObject["commandId"] }.distinct().size)
    assertEquals(2L, controller.report.value!!.generation)
    assertFalse(controller.retryFailed(partial))
  }

  @Test fun missingReadOnlyOrBrokenHostsNeverHideAnotherMembersOutcome() = runTest {
    val controller = GroupWriteController(this) { ref ->
      when (ref) {
        laptop.ref -> null
        server.ref -> GroupAccess.ReadOnly
        else -> error("Session closed")
      }
    }
    controller.dissolve(target)
    runCurrent()
    assertEquals(listOf("Host offline", "Read-only access", "Session closed"), controller.report.value!!.failures.map { it.second })
    assertTrue(sent.isEmpty())
  }
}
