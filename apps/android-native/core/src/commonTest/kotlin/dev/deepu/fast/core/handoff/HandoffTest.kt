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

  private inner class Host(override val ref: ThreadRef = here) : HandoffHost {
    var online = true
    var busy = false
    var request: String? = null
    var requestFailure: Outcome<Nothing>? = null
    var item = """{"item":{"id":"item","threadId":"chat","type":"handoff_request","handoffStatus":"pending"}}"""
    override fun requestId() = request
    var status = idle
    var offer = options
    var result: Outcome<String> = Outcome.Ok(moved)
    var cancelFailure: Outcome<Nothing>? = null
    var statusFailure: Outcome<Nothing>? = null
    var mayAdopt = true
    val adoptions = mutableListOf<ThreadRef>()
    var pause: CompletableDeferred<Unit>? = null
    val requests = mutableListOf<Pair<String, String>>()

    override fun blocked(pendingRequest: Boolean) = if (busy && !pendingRequest) "Running" else null
    override fun targets(options: List<HandoffOption>) = options.map { it.target(source, if (online) projects else emptyList(), null) }
    override fun available(target: HandoffTarget, folder: HandoffFolder) = folder.fromPeer || online

    override suspend fun adopt(destination: ThreadRef): Outcome<Unit> {
      adoptions += destination
      return call(HandoffCodec.adopt, destination.threadId) { mayAdopt }
    }

    override suspend fun <P, R> call(rpc: Rpc<P, R>, input: P, allowed: () -> Boolean): Outcome<R> {
      if (!allowed()) return Outcome.NotPermitted
      requests += rpc.tag to rpc.encode(input)
      val payload = when (rpc.tag) {
        "orchestration.getThreadProjection" -> {
          statusFailure?.let { return it }
          status.also { pause?.await() }
        }
        "orchestration.getTurnItem" -> {
          requestFailure?.let { return it }
          item
        }
        "threadHandoff.options" -> offer
        "threadHandoff.start" -> when (val reply = result) {
          is Outcome.Ok -> reply.value
          Outcome.Unconfirmed -> return Outcome.Unconfirmed
          is Outcome.Refused -> return reply
          else -> error("Unexpected result")
        }
        "threadHandoff.cancel" -> {
          cancelFailure?.let { return it }
          "{}"
        }
        "threadHandoff.adopt" -> "{}"
        else -> error(rpc.tag)
      }
      val reader = JsonReader(payload)
      return Outcome.Ok(rpc.read(reader)).also { reader.expectEnd() }
    }
  }

  @Test fun activeTurnRequiresAPendingAgentRequestAndAdoptsOnlyAfterDeparture() = runTest {
    val host = Host().apply {
      request = "item"
      busy = true
      result = Outcome.Ok(pending)
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    val choosing = assertIs<HandoffState.Choosing>(controller.state.value)
    assertEquals("item", choosing.requestId)
    controller.move(there, null)
    controller.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Pending>(controller.state.value)
    assertEquals("""{"threadId":"chat","environmentId":"target","projectId":"web","turnItemId":"item"}""", host.requests.last().second)
    assertTrue(host.adoptions.isEmpty())
    host.status = projection(moved)
    testScheduler.advanceUntilIdle()
    assertEquals(listOf(ThreadRef(there, ThreadId("imported"))), host.adoptions)
  }

  @Test fun lookupFailureOrMissingOrMismatchedItemNeverFallsBackToAnOrdinaryMove() = runTest {
    val host = Host().apply {
      request = "item"
      requestFailure = Outcome.Offline
    }
    val valid = host.item
    val controller = HandoffController(this, host)
    val responses = listOf(
      """{"item":null}""",
      valid.replace("chat", "other"),
      valid.replace("handoff_request", "message"),
      valid,
    )
    for (response in responses) {
      testScheduler.runCurrent()
      assertTrue(assertIs<HandoffState.Failed>(controller.state.value).message.contains("move request"))
      controller.move(there, web)
      assertTrue(host.requests.none { it.first == "threadHandoff.start" })
      host.requestFailure = null
      host.item = response
      controller.refresh()
    }
    testScheduler.runCurrent()
    controller.move(there, web)
    testScheduler.runCurrent()
    assertTrue(host.requests.single { it.first == "threadHandoff.start" }.second.contains(""""turnItemId":"item""""))
  }

  @Test fun answeredRequestCannotAuthorizeAnActiveTurnOrHideANewerRequest() = runTest {
    val host = Host().apply {
      busy = true
      request = "item"
      item = item.replace("pending", "declined")
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertIs<HandoffState.Failed>(controller.state.value)
    host.busy = false
    controller.refresh()
    testScheduler.runCurrent()
    assertNull(assertIs<HandoffState.Choosing>(controller.state.value).requestId)
    host.request = "new-item"
    controller.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Failed>(controller.state.value)
    assertTrue(host.requests.none { it.first == "threadHandoff.start" })
  }

  @Test fun missingScratchFlagCannotAuthorizeAProjectlessMove() = runTest {
    val host = Host().apply {
      online = false
      offer = """{"options":[{"environmentId":"target","projectId":null,"label":"Office","reason":null}]}"""
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertNotNull(assertIs<HandoffState.Choosing>(controller.state.value).targets.single().unavailable)
    controller.move(there, null)
    testScheduler.runCurrent()
    assertTrue(host.requests.none { it.first == "threadHandoff.start" })
  }

  @Test fun aReplacedAgentRequestCannotAuthorizeTheDisplayedMove() = runTest {
    val host = Host().apply { request = "item" }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertEquals("""{"threadId":"chat","itemId":"item"}""", host.requests.single { it.first == "orchestration.getTurnItem" }.second)
    host.request = "new-item"
    controller.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Failed>(controller.state.value)
    assertTrue(host.requests.none { it.first == "threadHandoff.start" })
  }

  @Test fun scratchMoveSkipsProjectSelectionAndOmitsTheProjectId() = runTest {
    val host = Host().apply {
      offer = """{"options":[{"environmentId":"target","projectId":null,"label":"Office","reason":null}],"scratch":true}"""
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    val target = assertIs<HandoffState.Choosing>(controller.state.value).targets.single()
    assertTrue(target.scratch)
    assertTrue(target.folders.isEmpty())
    controller.move(there, web)
    controller.move(there, null)
    testScheduler.runCurrent()
    assertEquals("""{"threadId":"chat","environmentId":"target"}""", host.requests.single { it.first == "threadHandoff.start" }.second)
  }

  @Test fun successfulDepartureAdoptsTheImportedThread() = runTest {
    val host = Host()
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.move(there, web)
    testScheduler.advanceUntilIdle()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertEquals(listOf(ThreadRef(there, ThreadId("imported"))), host.adoptions)
    assertEquals(listOf("""{"threadId":"imported"}"""), host.requests.filter { it.first == "threadHandoff.adopt" }.map { it.second })
  }

  @Test fun onlyFencedImportsOfferAdoptionAndDenialDoesNotUndoDeparture() = runTest {
    val imported = ThreadRef(there, ThreadId("thread:import:1"))
    val host = Host(imported).apply {
      status = """{"thread":{"id":"thread:import:1","linkOrigin":{"access":"workspace-write"}}}"""
      mayAdopt = false
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    assertIs<HandoffState.AwaitingAdoption>(controller.state.value)
    controller.adopt()
    testScheduler.runCurrent()
    assertNotNull(assertIs<HandoffState.AwaitingAdoption>(controller.state.value).error)
    host.mayAdopt = true
    host.status = """{"thread":{"id":"thread:import:1","linkOrigin":{"adopted":true}}}"""
    controller.adopt()
    controller.adopt()
    testScheduler.runCurrent()
    assertIs<HandoffState.Choosing>(controller.state.value)
    assertEquals(1, host.requests.count { it.first == "threadHandoff.adopt" })
    assertTrue(host.adoptions.all { it == imported })

    val sourceHost = Host().apply { mayAdopt = false }
    val move = HandoffController(this, sourceHost)
    testScheduler.runCurrent()
    move.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Moved>(move.state.value)
    assertFalse(sourceHost.requests.any { it.first == "threadHandoff.adopt" })
  }

  @Test fun lostImportAcknowledgementResumesConfirmationWithoutStartingAgain() = runTest {
    val host = Host().apply { result = Outcome.Refused("ThreadHandoffError", "Import not confirmed") }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    host.status = projection(departing)
    controller.move(there, web)
    testScheduler.runCurrent()
    assertTrue(assertIs<HandoffState.Departing>(controller.state.value).confirming)
    host.status = projection(moved)
    testScheduler.advanceUntilIdle()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertTrue(host.adoptions.isEmpty())
    assertEquals(1, host.requests.count { it.first == "threadHandoff.start" })
  }

  @Test fun refusedStartDoesNotAdoptAnotherClientsMoveToTheSameComputer() = runTest {
    val host = Host().apply { result = Outcome.Refused("ThreadHandoffError", "Already moving") }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    host.status = projection(moved)
    controller.move(there, web)
    testScheduler.runCurrent()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertTrue(host.adoptions.isEmpty())
  }

  @Test fun refreshReplacesThePollWithoutAdoptingAnotherMove() = runTest {
    val host = Host().apply { result = Outcome.Ok(pending) }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.move(there, web)
    testScheduler.runCurrent()
    host.status = projection(pending)
    controller.refresh()
    testScheduler.runCurrent()
    host.status = projection(moved.replace("move-1", "move-2"))
    testScheduler.advanceUntilIdle()
    assertIs<HandoffState.Moved>(controller.state.value)
    assertTrue(host.adoptions.isEmpty())
    assertEquals(3, host.requests.count { it.first == "orchestration.getThreadProjection" })
  }

  @Test fun cancelRacingDepartureFollowsTheSourceProjection() = runTest {
    val host = Host().apply {
      status = projection(pending)
      cancelFailure = Outcome.Refused("ThreadHandoffError", "No move to cancel")
    }
    val controller = HandoffController(backgroundScope, host)
    testScheduler.runCurrent()
    host.status = projection(moved)
    controller.cancel()
    testScheduler.runCurrent()
    assertIs<HandoffState.Moved>(controller.state.value)
  }

  @Test fun refusedDismissalRetainsTheFailedMoveId() = runTest {
    val host = Host().apply {
      status = projection(failed)
      cancelFailure = Outcome.Refused("ThreadHandoffError", "Try again")
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.cancel()
    testScheduler.runCurrent()
    assertEquals("move-1", assertIs<HandoffState.Failed>(controller.state.value).id)
    host.statusFailure = Outcome.Offline
    controller.cancel()
    testScheduler.runCurrent()
    assertEquals("move-1", assertIs<HandoffState.Failed>(controller.state.value).id)
  }

  @Test fun linkedComputerWithoutADirectSessionKeepsItsResolvedProjectAndChoices() {
    val option = HandoffCodec.options.read(JsonReader(options)).single()
    val resolved = option.copy(projectId = web, reason = null, selectionRequired = false, choices = emptyList())
      .target(source, emptyList(), null)
    assertNull(resolved.unavailable)
    assertEquals(web, resolved.suggested)
    val manual = option.target(source, emptyList(), null)
    assertNull(manual.unavailable)
    assertEquals(option.choices, manual.folders)
  }

  @Test fun ambiguousCheckoutsNeedAnExplicitChoice() {
    val option = HandoffCodec.options.read(JsonReader(options)).single().copy(choices = emptyList())
    val other = project("other", "D:/repo/other")
    for (folders in listOf(listOf(projects.first(), other), listOf(projects.last(), project("second", "E:/repo/web", "E:/repo")))) {
      assertNull(option.target(source, folders, null).suggested)
    }
  }

  @Test fun onlyCompleteCheckoutsCanEstablishAUniqueSubfolderMatch() {
    val peer = HandoffCodec.options.read(JsonReader(options)).single()
    val option = peer.copy(choices = peer.choices + HandoffFolder(web, "Web", "D:/repo/WEB"))
    val extra = project("extra", "/other", "/")
    assertNull(option.target(source, projects, null).suggested)
    assertNull(option.target(source, projects + extra.copy(repositoryIdentity = null), null).suggested)
    assertNull(option.target(source, projects + project("extra", "/other"), null).suggested)
    assertEquals(web, option.target(source, projects + extra, null).suggested)
  }

  @Test fun incompleteChoicesRequireAnExplicitFolderAndSendOnlyTheChosenOverrideOnce() = runTest {
    val host = Host()
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    val target = assertIs<HandoffState.Choosing>(controller.state.value).targets.single()
    assertNull(target.suggested)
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

  @Test fun rejectsReadOnlyArchivedAndTitleOnlyMatches() {
    val option = HandoffCodec.options.read(JsonReader(options)).single()
    assertNotNull(option.copy(selectionRequired = false).target(source, projects, null).unavailable)
    assertNotNull(option.copy(environmentId = here.environmentId).target(source, projects, null).unavailable)
    val archived = projects.last().copy(archivedAt = Timestamp(1))
    val namesake = projects.first().copy(title = source.title, repositoryIdentity = null)
    val target = option.target(source, listOf(archived, namesake), null)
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

  @Test fun peerProjectSurvivesAConflictingScratchFieldAndInvalidTransfersNeverBecomeSuccess() = runTest {
    val host = Host().apply {
      online = false
      offer = """{"scratch":true,"options":[{"environmentId":"target","projectId":"web","reason":null,"label":"Office"}]}"""
    }
    val controller = HandoffController(this, host)
    testScheduler.runCurrent()
    controller.move(there, null)
    controller.move(there, web)
    testScheduler.runCurrent()
    assertEquals("""{"threadId":"chat","environmentId":"target","projectId":"web"}""", host.requests.single { it.first == "threadHandoff.start" }.second)
    assertFailsWith<WireFault> { HandoffCodec.start.read(JsonReader(pending.replace("pending", "departed"))) }
    assertFailsWith<WireFault> { HandoffCodec.start.read(JsonReader(pending.replace("pending", "unknown"))) }
    assertEquals("""{"threadId":"a\"b","handoffId":"one\\two"}""", HandoffCodec.cancel.encode(CancelMove(ThreadId("a\"b"), "one\\two")))
  }
}
