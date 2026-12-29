package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.SendOffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    open.rig.pass(1_000)
    open.rig.restart()
    val back = open.rig.screen(open.ref)
    open.rig.pass(1_000)
    assertEquals(edit, back.handle.editing.value)
    assertTrue(open.sent().isEmpty())
    assertEquals("a message of its own", back.field)
    back.handle.revise(null)
    open.rig.pass(1_000)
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
    assertNotNull(open.screen.handle.send("Use the clean task", open.model.composer))
    open.rig.pass()
    assertEquals(listOf("runtime-request.respond", "message.dispatch"), open.kinds())
    assertEquals("decline", open.sent()[0].string("decision"))
    assertEquals(listOf("Use the clean task", "steer"), open.sent()[1].let { listOf(it.string("text"), it.string("deliveryIntent")) })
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
