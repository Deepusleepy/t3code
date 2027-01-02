package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.UserMessageRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class RunControlTest {
  private class Open(val rig: CoreRig, val ref: ThreadRef) {
    val id = ref.threadId.value
    var screen = rig.screen(ref)

    val model
      get() = screen.model

    val queue: List<QueuedMessage>
      get() = model.queue.messages

    fun words() = queue.map { it.text }

    suspend fun redirect(text: String): Boolean {
      val composer = model.composer
      return screen.handle.redirect(text, composer, composer.redirects.first(), emptyList()) { screen.field == text }
    }

    fun reopen() {
      rig.restart()
      screen = rig.screen(ref)
      rig.pass(1_000)
    }

    fun act(action: ThreadAction) = screen.handle.act(action)

    fun sent() = rig.world.ledger.committed.values.filter { it.string("type") != "thread.visit" }

    fun kinds() = sent().map { it.string("type") }
  }

  private suspend fun TestScope.open(prepare: (CoreRig, String) -> Unit = { _, _ -> }): Open {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    val ref = rig.ref(1)
    prepare(rig, ref.threadId.value)
    return Open(rig, ref).also { rig.pass() }
  }

  private fun CoreRig.online() {
    host.refuseUpgrades = null
    core.network(NetworkEvent.Available)
    pass(60_000)
  }

  @Test
  fun aMessageGoesToTheAgentAtWorkOrWaitsAsThePersonPicked() = runTest {
    val open = open { rig, id -> rig.world.work(id) }
    assertEquals(listOf(SendOffer.Steer, SendOffer.Queue), open.model.composer.offers)
    assertNotNull(open.screen.handle.send("now", open.model.composer))
    assertNotNull(open.screen.handle.send("later", open.model.composer, offer = SendOffer.Queue))
    open.rig.pass()
    assertEquals(listOf("steer", "start_immediately"), open.sent().first { it.string("text") == "now" }.let { listOf(it.string("deliveryIntent"), (it["dispatchMode"] as JsonObject).string("type")) })
    assertEquals(listOf("later"), open.words())
    open.rig.assertQuiet()
  }

  @Test
  fun whileAStopIsUnderWayAMessageOnlyWaitsAndNothingIsSentIntoTheRun() = runTest {
    val open = open { rig, id ->
      rig.world.stopSlowly(id)
      rig.world.work(id)
      rig.world.queue(id, listOf("a"), paused = false)
    }
    val stop = assertNotNull(open.model.stop)
    assertFalse(stop.isUnderWay)
    open.act(ThreadAction.Stop(stop))
    open.rig.pass()
    assertTrue(assertNotNull(open.model.stop).isUnderWay)
    assertEquals(listOf(SendOffer.Queue), open.model.composer.offers)
    assertTrue(open.model.queue.stopping)
    open.rig.world.stopped(open.id)
    open.rig.pass()
    assertNull(open.model.stop)
    assertTrue(open.model.queue.held)
    assertEquals(listOf(SendOffer.Queue), open.model.composer.offers, "a message joins the held queue")
    assertEquals(1, open.model.composer.releasesHeld)
    open.rig.assertQuiet()
  }

  @Test
  fun theQueueIsReorderedRewrittenSentNowAndTakenBack() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("a", "b", "c", "d"), paused = false)
    }
    open.act(ThreadAction.MoveQueued(open.queue[2], open.queue[0]))
    open.rig.settle()
    assertEquals(listOf("c", "a", "b", "d"), open.words(), "the move shows at the touch")
    open.rig.pass()
    assertEquals(listOf("c", "a", "b", "d"), open.words(), "and the host agrees")
    assertTrue(open.queue.all { it.operation == null })

    open.act(ThreadAction.EditQueued(open.queue[1], QueuedEdit(open.queue[1].run, "a, reworded")))
    open.rig.settle()
    assertEquals("a, reworded", open.words()[1])
    open.rig.pass()
    assertEquals(listOf("c", "a, reworded", "b", "d"), open.words())

    open.act(ThreadAction.CancelQueued(open.queue[3]))
    open.act(ThreadAction.SendQueued(open.model.queue, open.queue[0]))
    open.rig.pass()
    assertEquals(listOf("a, reworded", "b"), open.words())
    assertEquals(listOf("queued-run.reorder", "queued-run.edit", "queued-run.cancel", "queued-message.promote-to-steer"), open.kinds())
    assertTrue(open.model.operations.isEmpty())
    open.rig.assertQuiet()
  }

  @Test
  fun aChangeToTheQueueMadeOfflineIsRefusedInWordsAndNeverGoesLater() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("a", "b"), paused = false)
    }
    open.rig.offline()
    open.act(ThreadAction.MoveQueued(open.queue[1], open.queue[0]))
    open.rig.pass()
    assertEquals(listOf("a", "b"), open.words())
    assertEquals(listOf(ActionKind.MoveQueued to OperationPhase.Refused), open.model.operations.map { it.kind to it.phase })
    assertEquals(Refusal.Offline, open.model.operations.single().refusal)
    open.rig.online()
    assertEquals(listOf("a", "b"), open.words())
    assertTrue(open.sent().isEmpty())
  }

  @Test
  fun aRewriteOutlivesTheScreenAndTheAppAndLeavesTheDraftAlone() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("a"), paused = false)
    }
    open.screen.type("a message of its own")
    val message = open.queue.single()
    val edit = message.rewrite().copy(text = "a, half reword")
    open.screen.handle.revise(edit)
    open.rig.offline()
    open.act(ThreadAction.EditQueued(message, edit))
    open.rig.pass(open.rig.bounds.draftSaveMs + 500)
    open.rig.restart()
    val back = open.rig.screen(open.ref)
    open.rig.pass(1_000)
    assertEquals(edit, back.handle.editing.value)
    assertTrue(open.sent().isEmpty())
    assertEquals("a message of its own", back.field)
    back.handle.revise(null)
    open.rig.pass(open.rig.bounds.draftSaveMs + 500)
    open.rig.restart()
    assertNull(open.rig.core.thread(open.ref).editing.value)
  }

  @Test
  fun anEditTheHostDidNotTakeKeepsItsWords() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("a"), paused = false)
    }
    val message = open.queue.single()
    open.rig.offline()
    open.rig.world.elsewhere(open.id, "queued-run.cancel", "runId" to message.run.value)
    open.act(ThreadAction.EditQueued(message, QueuedEdit(message.run, "a, too late")))
    open.rig.online()
    assertTrue(open.queue.isEmpty())
    val late = open.model.operations.single { it.kind == ActionKind.EditQueued }
    assertEquals("a, too late", (late.decision as DecisionSummary.EditQueued).text)
    assertTrue(late.canDiscard)
  }

  @Test
  fun wordsFromARewriteGoAsANewMessageWithoutTouchingTheDraft() = runTest {
    val open = open()
    open.screen.type("mine")
    assertNotNull(open.screen.handle.send("from the rewrite", open.model.composer, keepsDraft = true))
    open.rig.pass(1_000)
    assertEquals(listOf("from the rewrite"), open.sent().mapNotNull { it.string("text") })
    assertEquals("mine", open.rig.stored(open.ref).first?.text)
  }

  @Test
  fun redirectingAnApprovalDeclinesItAndTellsTheAgentInstead() = runTest {
    val open = open { rig, id -> rig.world.ask(id, listOf("rq" to "Run rm -rf build?")) }
    assertEquals(listOf(SendOffer.Redirect, SendOffer.Queue), open.model.composer.offers)
    open.screen.type("Use the clean task")
    val run = assertNotNull(open.model.stop).run.value
    assertTrue(open.redirect("Use the clean task"))
    open.rig.pass()
    assertEquals(listOf("runtime-request.respond", "message.dispatch"), open.kinds())
    assertEquals("decline", open.sent()[0].string("decision"))
    assertEquals("Use the clean task", open.sent()[1].string("text"))
    val mode = open.sent()[1]["dispatchMode"] as JsonObject
    assertEquals("steer_active", mode.string("type"))
    assertEquals(run, mode.string("targetRunId"))
  }

  @Test
  fun aRedirectCannotLeaveOnAnotherConnectionAfterItsImageUpload() = runTest {
    val rig = CoreRig(this)
    val uploading = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Int>()
    rig.blobs = object : Blobs by Blobs.NONE {
      override suspend fun exists(path: String) = true

      override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int {
        uploading.complete(Unit)
        return finish.await()
      }
    }
    rig.start()
    rig.pair()
    val ref = rig.ref(1)
    rig.world.ask(ref.threadId.value, listOf("rq" to "Publish?"))
    val open = Open(rig, ref)
    rig.pass()
    val handle = open.screen.handle
    handle.attach(listOf(ImageSource { PreparedImage("photo", "thumb", "photo.png", "image/png", 10, 4, 4) }))
    rig.pass()
    val composer = open.model.composer
    val image = handle.images.value.images.single()
    assertTrue(handle.redirect("Use staging", composer, composer.redirects.single(), listOf(image)) { true })
    rig.pass()
    assertTrue(uploading.isCompleted)
    rig.offline()
    rig.online()
    finish.complete(204)
    rig.pass()
    assertEquals(listOf("runtime-request.respond"), open.kinds())
    val row = open.model.rows.filterIsInstance<UserMessageRow>().single { it.text == "Use staging" }
    assertEquals(OperationPhase.Over, (row.delivery as Delivery.Pending).operation.phase)
    rig.assertQuiet()
  }

  @Test
  fun aSecondRefusedDeclineLeavesTheDraftAndDoesNotSteer() = runTest {
    val open = open { rig, id -> rig.world.ask(id, listOf("first" to "Build?", "last" to "Publish?")) }
    open.rig.world.refuseOnce(open.model.composer.redirects.last().request.value)
    open.screen.type("Only lint")
    assertFalse(open.redirect("Only lint"))
    open.rig.pass(open.rig.bounds.draftSaveMs + 500)
    assertEquals(listOf("runtime-request.respond"), open.kinds())
    assertEquals("Only lint", open.rig.stored(open.ref).first?.text)
  }

  @Test
  fun aNewApprovalOrNewWordsDuringADeclineCancelTheRedirect() = runTest {
    for (another in listOf(true, false)) {
      val open = open { rig, id -> rig.world.ask(id, listOf("first" to "Build?")) }
      open.rig.host.faults.delay(500) { it.tag == "Exit" && it.text.contains("\"sequence\"") }
      open.screen.type("Only lint")
      val redirected = async { open.redirect("Only lint") }
      open.rig.pass()
      assertEquals(listOf("runtime-request.respond"), open.kinds())
      assertFalse(redirected.isCompleted)
      if (another) open.rig.world.ask(open.id, listOf("second" to "Publish?"), sameRun = true)
      else open.screen.type("New draft")
      open.rig.pass(open.rig.bounds.draftSaveMs + 500)
      assertFalse(redirected.await())
      assertEquals(listOf("runtime-request.respond"), open.kinds())
      assertEquals(open.screen.field, open.rig.stored(open.ref).first?.text)
    }
  }

  @Test
  fun anAmbiguousDeclineCannotReleaseTheSteer() = runTest {
    val open = open { rig, id -> rig.world.ask(id, listOf("first" to "Build?")) }
    open.rig.host.faults.drop { it.tag == "Exit" && it.text.contains("\"sequence\"") }
    open.screen.type("Only lint")
    val redirected = async { open.redirect("Only lint") }
    open.rig.pass()
    open.rig.offline()
    assertFalse(redirected.await())
    open.rig.online()
    assertEquals(listOf("runtime-request.respond"), open.kinds())
    assertEquals("Only lint", open.screen.field)
  }

  @Test
  fun aLateEditAndANewerRewriteBothSurviveRestartUntilRecovered() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("first", "second"), paused = false)
    }
    val message = open.queue.first()
    val edit = QueuedEdit(message.run, "late edit", setOf("photo-a", "photo-b"))
    val model = ModelPick("codex", "test-model", listOf(ModelOption("reasoning", OptionValue.Text("high"))))
    open.screen.handle.revise(edit)
    open.rig.host.onClientWrite = { frame ->
      if ("queued-run.edit" in frame) open.rig.world.elsewhere(open.id, "queued-run.cancel", "runId" to message.run.value)
    }
    open.act(ThreadAction.EditQueued(message, edit, model))
    open.rig.pass(2_000)
    assertNull(open.screen.handle.editing.value)
    assertTrue(open.model.operations.single { it.kind == ActionKind.EditQueued }.canDiscard)
    val newer = QueuedEdit(open.queue.single().run, "unsaved rewrite")
    open.screen.handle.revise(newer)
    open.rig.pass(open.rig.bounds.draftSaveMs + 500)
    open.reopen()
    val late = open.model.operations.single { it.kind == ActionKind.EditQueued }
    assertEquals(model, (late.decision as DecisionSummary.EditQueued).model)
    assertFalse(open.screen.handle.recoverEdit(late))
    assertEquals(newer, open.screen.handle.editing.value)
    open.screen.handle.revise(null)
    assertTrue(open.screen.handle.recoverEdit(late))
    open.rig.pass(1_000)
    open.reopen()
    assertEquals(edit, open.screen.handle.editing.value)
    assertTrue(open.model.operations.none { it.kind == ActionKind.EditQueued })
  }

  @Test
  fun retryingPreparationReusesTheRunButNotItsStop() = runTest {
    val open = open { rig, id ->
      val run = rig.world.failSetup(id, "No space")
      rig.world.elsewhere(id, "prepared-run.retry", "runId" to run)
    }
    val stop = assertNotNull(open.model.stop)
    repeat(2) {
      if (it > 0) {
        open.rig.world.elsewhere(open.id, "prepared-run.retry", "runId" to stop.run.value)
        open.rig.pass()
      }
      val current = assertNotNull(open.model.stop)
      assertEquals(stop.run, current.run)
      assertFalse(current.isUnderWay)
      repeat(2) { open.act(ThreadAction.Stop(current)) }
      open.rig.pass()
      assertNull(open.model.stop)
    }
    assertEquals(listOf("run.interrupt", "run.interrupt"), open.kinds())
  }

  @Test
  fun catchingUpPastAnInterruptAndRemoteSetupRetryReleasesTheOldStop() = runTest {
    for (snapshot in listOf(false, true)) {
      val open = open { rig, id ->
        val run = rig.world.failSetup(id, "No space")
        rig.world.elsewhere(id, "prepared-run.retry", "runId" to run)
      }
      val stop = assertNotNull(open.model.stop)
      val rig = open.rig
      val connection = rig.host.connections.last().index
      rig.host.faults.drop { it.connection == connection && it.text.contains("run_interrupt_request") }
      open.act(ThreadAction.Stop(stop))
      rig.pass()
      assertEquals(OperationPhase.Sent, open.model.stop?.operation?.phase)
      rig.offline()
      rig.world.elsewhere(open.id, "prepared-run.retry", "runId" to stop.run.value)
      if (snapshot) rig.world.trimHistory(open.id)
      rig.online()
      val current = assertNotNull(open.model.stop)
      assertEquals(stop.run, current.run)
      assertFalse(current.isUnderWay)
      repeat(2) { open.act(ThreadAction.Stop(current)) }
      rig.pass()
      assertEquals(listOf("run.interrupt", "run.interrupt"), open.kinds())
      assertNull(open.model.stop)
      rig.assertQuiet()
    }
  }

  @Test
  fun stopAllKeepsItsBackgroundTargetAfterProcessDeath() = runTest {
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.background(id, "command", description = "Server")
      rig.world.stopped(id)
    }
    val stop = assertNotNull(open.model.stop)
    assertTrue(stop.leftBehind)
    open.rig.host.faults.refuseWrite = { "run.interrupt" in it }
    open.act(ThreadAction.Stop(stop))
    open.rig.pass()
    open.rig.host.faults.refuseWrite = { false }
    open.reopen()
    val retry = assertNotNull(open.model.stop?.operation)
    assertTrue(retry.canRetry)
    open.screen.handle.retry(retry)
    open.rig.pass()
    assertEquals(listOf("run.interrupt"), open.kinds())
    assertFalse("leftBehind" in open.sent().single())
    assertNull(open.model.stop)
  }

  @Test
  fun anAcceptedPromotionThatLeavesTheMessageQueuedAllowsTakingItBack() = runTest {
    for (starting in listOf(false, true)) {
      val text = if (starting) "more" else "/review"
      val open = open { rig, id ->
        rig.world.work(id)
        if (starting) rig.world.starting(id)
        rig.world.queue(id, listOf("first", text), paused = false)
      }
      open.act(ThreadAction.SendQueued(open.model.queue, open.queue.last()))
      open.rig.pass()
      assertEquals(if (starting) listOf("first", text) else listOf(text, "first"), open.words())
      val stillQueued = open.queue.single { it.text == text }
      assertNull(stillQueued.operation)
      open.act(ThreadAction.CancelQueued(stillQueued))
      open.rig.pass()
      assertEquals(listOf("first"), open.words())
      assertEquals(listOf("queued-message.promote-to-steer", "queued-run.cancel"), open.kinds())
    }
  }

  @Test
  fun aRefusedAnswerStaysSeparateFromTheNextDraftAcrossScreenReopen() = runTest {
    for (storageFailure in listOf(true, false)) {
      val open = open { rig, id -> rig.world.askOne(id, "q", "Which branch?") }
      val card = assertNotNull(open.model.composer.answers)
      if (storageFailure) open.rig.driver.failStatement = { if (it.startsWith("INSERT INTO outbox(")) IllegalStateException("disk full") else null }
      else open.rig.world.refuseOnce("q")
      open.rig.disk.holding = true
      open.screen.type("release")
      val action = ThreadAction.Answer(card, mapOf("answer" to AnswerValue.Single("release")))
      val id = assertNotNull(open.screen.handle.answerFromBox(action, open.screen.field))
      open.rig.settle()
      open.screen.type("new draft")
      open.screen.leave()
      open.rig.disk.release()
      open.rig.pass(1_000)
      val back = open.rig.screen(open.ref)
      open.rig.pass()
      assertEquals("new draft", back.field)
      assertEquals(mapOf(id to "release"), back.handle.returnedAnswers.value)
      if (!storageFailure) {
        open.reopen()
        assertEquals("release\n\nnew draft", open.screen.field)
        continue
      }
      back.handle.dismissAnswer(id)
      assertTrue(back.handle.returnedAnswers.value.isEmpty())
    }
  }

  @Test
  fun oneQuestionThatTakesWordsIsAnsweredFromTheBoxAndTwoAreNot() = runTest {
    val one = open { rig, id -> rig.world.askOne(id, "rq", "Which branch?") }
    assertEquals(listOf(SendOffer.Answer, SendOffer.Queue), one.model.composer.offers)
    assertEquals("rq", one.model.composer.answers?.request?.value)
    val two = open { rig, id -> rig.world.askQuestions(id, listOf("rq" to "Plan")) }
    assertEquals(listOf(SendOffer.Queue), two.model.composer.offers)
    assertNull(two.model.composer.answers)
  }

  @Test
  fun whatRunsIsNamedAndWhatAFinishedRunLeftBehindCanBeStopped() = runTest {
    val open = open { rig, id -> rig.world.work(id) }
    open.rig.world.command(open.id, "vp test run")
    open.rig.world.subagent(open.id, "Check the tablet", child = "thread-9")
    open.rig.world.command(open.id, "vp lint", over = true)
    open.rig.pass()
    assertEquals(listOf(RunningKind.Command to "vp test run", RunningKind.Subagent to "Check the tablet"), open.model.running.map { it.kind to it.label })
    assertEquals("thread-9", open.model.running.last().thread?.value)

    open.rig.world.background(open.id, "command", description = "Dev server :5173")
    open.rig.world.stopped(open.id)
    open.rig.pass()
    assertEquals(listOf("Dev server :5173"), open.model.running.map { it.label })
    val stop = assertNotNull(open.model.stop)
    assertTrue(stop.leftBehind)
    assertEquals(SendOffer.Send, open.model.composer.offer)
    open.act(ThreadAction.Stop(stop))
    open.rig.pass()
    assertTrue(open.model.running.isEmpty())
    assertNull(open.model.stop)
    open.rig.assertQuiet()
  }

  @Test
  fun aQueuedMessageShowsItsPhotosAndNeverTheHostsOwnNotes() = runTest {
    val photo = JsonObject(mapOf("type" to JsonPrimitive("image"), "id" to JsonPrimitive("img-1"), "name" to JsonPrimitive("one.png"), "mimeType" to JsonPrimitive("image/png"), "sizeBytes" to JsonPrimitive(9)))
    val open = open { rig, id ->
      rig.world.work(id)
      rig.world.queue(id, listOf("with a photo"), paused = false)
      rig.world.queue(id, listOf("A subagent finished"), paused = false, author = JsonObject(mapOf("notification" to JsonObject(mapOf("kind" to JsonPrimitive("background-work"))))))
    }
    open.rig.world.editImages(open.id, open.queue.first().messageId) { JsonArray(it + photo) }
    open.rig.pass()
    assertEquals(listOf("with a photo"), open.words())
    assertEquals(listOf("one.png"), open.queue.single().images.map { it.name })
  }

  @Test
  fun theFollowUpChoiceOutlivesTheApp() = runTest {
    val open = open { rig, id -> rig.world.work(id) }
    assertEquals(SendOffer.Steer, open.model.composer.offerFor(open.rig.core.followUp.value))
    open.rig.core.followUp(FollowUp.Queue)
    open.rig.pass()
    assertEquals(FollowUp.Queue, open.rig.restart().followUp.value)
    assertEquals(SendOffer.Queue, open.model.composer.offerFor(FollowUp.Queue))
  }
}
