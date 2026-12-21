package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class EvidenceTest {
  private val command = WorkEntry(ItemId("c1"), WorkKind.Command, FeedLabel.Said("make"), null, live = false, failed = true, exitCode = 2, evidence = EvidenceRef(EvidenceKind.Command, 1_000, fetches = true, running = false))

  private fun ClientRequest.fields(vararg names: String) = names.map { payload[it]?.jsonPrimitive?.content }

  private fun success(json: String) = Reply.Success(Json.parseToJsonElement(json))

  private fun CoreRig.grant(scope: String) {
    http = HttpTransport { request -> host.execute(request).let { it.copy(body = it.body.replace("\"scope\":\"orchestration\"", "\"scope\":\"$scope\"")) } }
  }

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
  fun aPlanIsWrittenInTheFolderShownAndTheHostsRefusalIsShown() = runTest {
    val rig = CoreRig(this)
    rig.grant("orchestration filesystem:write")
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    val folder = assertIs<SavePlace.Folder>(thread.savePlace())
    assertEquals("/work/project-app", folder.path)
    rig.host.onCall(WRITE) { success("""{"relativePath":"docs/plan.md"}""") }
    val saved = thread.saveFile(folder, " docs/plan.md ", "# Plan\n")
    rig.pass()
    assertEquals(FileWriteState.Ended(FileSave.Saved("docs/plan.md")), saved.state.value)
    assertEquals(listOf("/work/project-app", "docs/plan.md", "# Plan\n"), rig.host.requestsFor(WRITE).single().fields("cwd", "relativePath", "contents"))

    fun fails(because: String): FileWriteState {
      rig.host.onCall(WRITE) { Reply.Fail(Json.parseToJsonElement("""{"_tag":"ProjectWriteFileError",$because,"message":"No"}""") as JsonObject) }
      return thread.saveFile(folder, "plan.md", "x").also { rig.pass() }.state.value
    }
    assertEquals(FileWriteState.Ended(FileSave.Refused("No")), fails(""""failure":"workspace_path_outside_root""""))
    assertEquals(FileWriteState.Ended(FileSave.Broken("No")), fails(""""failure":"operation_failed","operation":"write-file""""))
    rig.assertQuiet()
  }

  @Test
  fun aSaveForAFolderTheThreadNoLongerWorksInWritesNothing() = runTest {
    val rig = CoreRig(this)
    rig.grant("orchestration filesystem:write")
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    val write = thread.saveFile(SavePlace.Folder("/work/elsewhere"), "plan.md", "x")
    rig.pass()
    assertEquals(FileWriteState.Ended(FileSave.Moved(SavePlace.Folder("/work/project-app"))), write.state.value)
    assertEquals(0, rig.host.requestsFor(WRITE).size)
  }

  @Test
  fun aSaveCancelledBeforeItIsSentWritesNothingAndOneThatWasSentCannotBeCancelled() = runTest {
    val rig = CoreRig(this)
    rig.grant("orchestration filesystem:write")
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    val folder = assertIs<SavePlace.Folder>(thread.savePlace())
    rig.host.onCall(WRITE) { success("""{"relativePath":"plan.md"}""") }

    val early = thread.saveFile(folder, "plan.md", "x")
    assertEquals(FileWriteState.Waiting, early.state.value)
    assertTrue(early.cancel())
    rig.pass()
    assertEquals(FileWriteState.Ended(FileSave.Cancelled), early.state.value)
    assertEquals(0, rig.host.requestsFor(WRITE).size)

    val lostOn = rig.host.connections.last().index
    rig.host.faults.drop { it.connection == lostOn && it.tag == "Exit" && it.text.contains("plan.md") }
    val sent = thread.saveFile(folder, "plan.md", "x")
    rig.pass()
    assertEquals(FileWriteState.Sent, sent.state.value)
    assertFalse(sent.cancel())
    rig.host.connections.last().kill()
    rig.pass()
    assertEquals(FileWriteState.Ended(FileSave.Unconfirmed), sent.state.value)
  }

  @Test
  fun aDeviceThatMayNotWriteFilesIsToldSoBeforeAnythingIsSent() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    assertEquals(SavePlace.NotPermitted, thread.savePlace())
  }

  private companion object {
    const val ITEM = "orchestration.getTurnItem"
    const val OUTPUT = "orchestration.subscribeCommandOutput"
    const val WRITE = "projects.writeFile"
  }
}
