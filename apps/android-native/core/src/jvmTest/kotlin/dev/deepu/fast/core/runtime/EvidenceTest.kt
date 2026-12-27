package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

class EvidenceTest {
  private val command = WorkEntry(ItemId("c1"), WorkKind.Command, FeedLabel.Said("make"), null, live = false, failed = true, exitCode = 2, evidence = EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = false))

  private fun ClientRequest.fields(vararg names: String) = names.map { payload[it]?.jsonPrimitive?.content }

  private fun success(json: String) = Reply.Success(Json.parseToJsonElement(json))

  @Test
  fun aCommandsOutputIsAskedForOnceWhenItsRowOpensAndNeverBefore() = runTest {
    val rig = CoreRig(this)
    rig.host.onCall(ITEM) { success("""{"item":{"id":"c1","type":"command_execution","status":"failed","updatedAt":"1970-01-01T00:00:01.000Z","input":"make","output":"no rule to make target"}}""") }
    rig.start()
    rig.pair()
    val ref = rig.ref(0)
    val thread = rig.core.thread(ref)
    rig.pass()
    assertEquals(0, rig.host.requestsFor(ITEM).size)

    repeat(2) {
      val opened = assertNotNull(thread.evidence(command))
      rig.pass()
      assertEquals(EvidenceState.Ready, opened.model.value.state)
      assertEquals("no rule to make target", opened.model.value.body!!.copyText())
      opened.close()
    }

    assertEquals(listOf(ref.threadId.value, "c1", "1970-01-01T00:00:01.000Z"), rig.host.requestsFor(ITEM).single().fields("threadId", "itemId", "revision"))
    thread.close()
    assertNull(thread.evidence(command))
    rig.assertQuiet()
  }

  @Test
  fun aCommandStreamsOnlyWhileTheAppIsInFrontAndStopsForGoodOnceTheHostIsForgotten() = runTest {
    val rig = CoreRig(this)
    rig.world.streamsCommandOutput = true
    val streams = ArrayList<HostStream>()
    rig.host.onStream(OUTPUT) { stream ->
      streams += stream
      stream.emit(Json.parseToJsonElement("""{"kind":"replace","text":"step ${streams.size}\n","truncated":false,"running":true}"""))
    }
    rig.start()
    val environment = rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    val opened = assertNotNull(thread.evidence(command.copy(evidence = EvidenceRef(EvidenceKind.Command, 0, fetches = true, running = true))))
    rig.pass()
    assertEquals(EvidenceState.Live, opened.model.value.state)

    rig.core.lifecycle(AppLifecycle.Background)
    rig.pass(60_000)
    assertTrue(streams.none { it.open })
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass(5_000)
    assertEquals("step 2", opened.model.value.body!!.copyText())
    assertEquals(EvidenceState.Live, opened.model.value.state)

    rig.core.forget(environment)
    rig.pass(60_000)
    assertEquals(2, streams.size)
    rig.assertQuiet()
  }

  @Test
  fun aCommandOpenedBeforeTheHostsAbilitiesAreKnownStillStreams() = runTest {
    val rig = CoreRig(this)
    rig.world.streamsCommandOutput = true
    rig.host.onStream(OUTPUT) { stream ->
      stream.emit(Json.parseToJsonElement("""{"kind":"replace","text":"error: the reason\n","truncated":true,"running":false}"""))
    }
    rig.start()
    rig.pair()
    val ref = rig.ref(0)
    val seen = rig.core.thread(ref)
    rig.pass()
    seen.close()
    rig.kill()
    rig.host.refuseUpgrades = 503
    val core = T3Core(rig.platform(CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))))
    rig.core = core
    val firstFrame = CompletableDeferred<Unit>()
    core.start(firstFrame)
    rig.settle()
    assertNull(core.facts.value[ref.environmentId])
    val opened = assertNotNull(core.thread(ref).evidence(command))
    rig.settle()
    firstFrame.complete(Unit)
    rig.host.refuseUpgrades = null
    rig.pass(30_000)
    assertEquals(EvidenceState.Ready, opened.model.value.state)
    assertEquals("error: the reason", opened.model.value.body!!.copyText().trim())
    assertEquals(0, rig.host.requestsFor(ITEM).size)
  }

  private companion object {
    const val ITEM = "orchestration.getTurnItem"
    const val OUTPUT = "orchestration.subscribeCommandOutput"
  }
}
