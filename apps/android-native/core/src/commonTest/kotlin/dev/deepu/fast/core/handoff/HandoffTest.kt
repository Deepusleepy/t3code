package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class HandoffTest {
  private val here = ThreadRef(EnvironmentId("source"), ThreadId("chat"))
  private val there = EnvironmentId("target")
  private val web = ProjectId("web")
  private val api = ProjectId("api")
  private val source = project("client", "/repo/web", "/repo").checkout(here.environmentId)
  private val projects = listOf(project("api", "D:/repo/api"), project("web", "D:/repo/WEB"))
  private val options = """{"other":[{"nested":true}],"options":[{"environmentId":"target","label":"Office","reason":"Choose a project","projectId":null,"projectSelectionRequired":true,"projectChoices":[{"id":"extra","title":"Other","workspaceRoot":"/other"}]}]}"""
  private val idle = """{"thread":{"id":"chat"}}"""
  private val pending = """{"state":"pending","handoffId":"move-1","environmentId":"target","label":"Office"}"""
  private val departing = pending.replace("pending", "departing").dropLast(1) + ""","confirmingImport":true}"""
  private val moved = pending.replace("pending", "departed").dropLast(1) + ""","threadId":"imported"}"""
  private val failed = pending.replace("pending", "failed").dropLast(1) + ""","lastError":"Checkout busy"}"""

  private fun projection(move: String) = """{"thread":{"id":"chat","handoff":$move},"messages":[]}"""

  private fun project(id: String, path: String, root: String = "D:/repo") = Project(
    ProjectId(id), id, path, RawJson("""{"canonicalKey":"org/repo","rootPath":"$root"}"""), Timestamp(1), Timestamp.None,
  )

  private inner class Host : HandoffHost {
    override val ref = here
    var online = true
    var busy = false
    var status = idle
    var offer = options
    var result: Outcome<String> = Outcome.Ok(moved)
    var pause: CompletableDeferred<Unit>? = null
    val requests = mutableListOf<Pair<String, String>>()

    override fun blocked() = if (busy) "Running" else null
    override fun targets(options: HandoffOptions) = options.options.map { it.target(source, options.scratch, online, projects, null) }
    override fun available(target: HandoffTarget, folder: HandoffFolder?) = online

    override suspend fun <P, R> call(rpc: Rpc<P, R>, input: P, allowed: () -> Boolean): Outcome<R> {
      if (!allowed()) return Outcome.NotPermitted
      requests += rpc.tag to rpc.encode(input)
      val payload = when (rpc.tag) {
        "orchestration.getThreadProjection" -> status.also { pause?.await() }
        "threadHandoff.options" -> offer
        "threadHandoff.start" -> when (val reply = result) {
          is Outcome.Ok -> reply.value
          Outcome.Unconfirmed -> return Outcome.Unconfirmed
          else -> error("Unexpected result")
        }
        "threadHandoff.cancel" -> "{}"
        else -> error(rpc.tag)
      }
      val reader = JsonReader(payload)
      return Outcome.Ok(rpc.read(reader)).also { reader.expectEnd() }
    }
  }

  @Test fun matchesTheSubfolderAcrossPlatformsAndSendsOnlyTheChosenOverrideOnce() = runTest {
    val host = Host()
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    val target = assertIs<HandoffState.Choosing>(controller.state.value).targets.single()
    assertEquals(web, target.suggested)
    assertEquals(setOf("web", "api", "extra"), target.folders.map { it.id.value }.toSet())
    controller.move(here.environmentId, web)
    controller.move(there, ProjectId("foreign"))
    controller.move(there, null)
    controller.move(there, api)
    controller.move(there, web)
    testScheduler.runCurrent()
    assertEquals(listOf("""{"threadId":"chat","environmentId":"target","projectId":"api"}"""),
      host.requests.filter { it.first == "threadHandoff.start" }.map { it.second })
    assertEquals(ThreadRef(there, ThreadId("imported")), assertIs<HandoffState.Moved>(controller.state.value).destination)
  }

  @Test fun rejectsOfflineReadOnlyArchivedAndTitleOnlyMatches() {
    val option = HandoffCodec.options.read(JsonReader(options)).options.single()
    assertNotNull(option.target(source, false, false, projects, null).unavailable)
    assertNotNull(option.copy(selectionRequired = false).target(source, false, true, projects, null).unavailable)
    assertNotNull(option.copy(environmentId = here.environmentId).target(source, false, true, projects, null).unavailable)
    val archived = projects.last().copy(archivedAt = Timestamp(1))
    val namesake = projects.first().copy(title = source.title, repositoryIdentity = null)
    val target = option.target(source, false, true, listOf(archived, namesake), null)
    assertNull(target.suggested)
    assertFalse(target.folders.any { it.id == archived.id })
  }

  @Test fun idleAndOnlineAreRecheckedAtConfirmation() = runTest {
    for (busy in listOf(true, false)) {
      val host = Host()
      val controller = HandoffController(this, host)
      testScheduler.runCurrent()
      controller.move(there, web)
      host.busy = busy
      host.online = busy
      testScheduler.runCurrent()
      assertIs<HandoffState.Failed>(controller.state.value)
      assertTrue(host.requests.none { it.first == "threadHandoff.start" })
    }
  }

  @Test fun lostReplyChecksStatusWithoutReplayingAndTracksImportToCompletion() = runTest {
    val host = Host().apply { result = Outcome.Unconfirmed }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Failed>(controller.state.value)
    host.status = projection(departing)
    controller.refresh()
    testScheduler.runCurrent()
    assertTrue(assertIs<HandoffState.Departing>(controller.state.value).confirming)
    controller.cancel()
    host.status = projection(moved)
    testScheduler.advanceUntilIdle()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertEquals(1, host.requests.count { it.first == "threadHandoff.start" })
    assertFalse(host.requests.any { it.first == "threadHandoff.cancel" })
    assertEquals("""{"threadId":"chat","fields":[]}""", host.requests.last().second)
  }

  @Test fun cancellationIsScopedToThePendingMoveAndBeatsAnOlderStatusReply() = runTest {
    val host = Host().apply { status = projection(pending) }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertIs<HandoffState.Pending>(controller.state.value)
    val reply = CompletableDeferred<Unit>()
    host.pause = reply
    testScheduler.advanceUntilIdle()
    controller.cancel()
    testScheduler.runCurrent()
    reply.complete(Unit)
    testScheduler.advanceUntilIdle()
    assertEquals("threadHandoff.cancel" to """{"threadId":"chat","handoffId":"move-1"}""", host.requests.last())
    assertEquals(HandoffState.Cancelled, controller.state.value)
  }

  @Test fun failedMoveCanBeRetriedButCannotReplaceANewerTransfer() = runTest {
    val host = Host().apply { status = projection(failed) }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertEquals(HandoffState.Failed("Checkout busy", "move-1"), controller.state.value)
    controller.refresh()
    testScheduler.runCurrent()
    assertIs<HandoffState.Choosing>(controller.state.value)
    host.result = Outcome.Ok(failed)
    controller.move(there, web)
    testScheduler.runCurrent()
    host.status = projection(moved.replace("move-1", "move-2"))
    controller.refresh()
    testScheduler.runCurrent()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertEquals(1, host.requests.count { it.first == "threadHandoff.start" })
  }

  @Test fun scratchOmitsProjectAndInvalidTransfersNeverBecomeSuccess() = runTest {
    val host = Host().apply { offer = """{"scratch":true,"options":[{"environmentId":"target","projectId":null,"reason":null,"label":"Office"}]}""" }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.move(there, web)
    controller.move(there, null)
    testScheduler.runCurrent()
    assertEquals("""{"threadId":"chat","environmentId":"target"}""", host.requests.last().second)
    assertFailsWith<WireFault> { HandoffCodec.start.read(JsonReader(pending.replace("pending", "departed"))) }
    assertFailsWith<WireFault> { HandoffCodec.start.read(JsonReader(pending.replace("pending", "unknown"))) }
    assertEquals("""{"threadId":"a\"b","handoffId":"one\\two"}""", HandoffCodec.cancel.encode(CancelMove(ThreadId("a\"b"), "one\\two")))
  }
}
