package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.fakehost.ClientRequest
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
    rig.host.onCall(ITEM) { success("""{"item":{"id":"c1","type":"command_execution","status":"failed","input":"make","output":"no rule to make target"}}""") }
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
  fun aPlanIsWrittenInTheThreadsWorkspaceAndTheHostsRefusalIsShown() = runTest {
    val rig = CoreRig(this)
    rig.grant("orchestration filesystem:write")
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    assertTrue(thread.savesFiles)
    rig.host.onCall(WRITE) { success("""{"relativePath":"docs/plan.md"}""") }
    val saved = thread.saveFile(" docs/plan.md ", "# Plan\n")
    rig.pass()
    assertEquals(FileSave.Saved("docs/plan.md"), saved.await())
    assertEquals(listOf("/work/project-app", "docs/plan.md", "# Plan\n"), rig.host.requestsFor(WRITE).single().fields("cwd", "relativePath", "contents"))

    rig.host.onCall(WRITE) { Reply.Fail(Json.parseToJsonElement("""{"_tag":"ProjectWriteFileError","message":"Path leaves the workspace"}""") as JsonObject) }
    val refused = thread.saveFile("../plan.md", "x")
    rig.pass()
    assertEquals(FileSave.Refused("Path leaves the workspace"), refused.await())
    rig.assertQuiet()
  }

  @Test
  fun aDeviceThatMayNotWriteFilesIsNotOfferedTheSaveAndSendsNothing() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    val thread = rig.core.thread(rig.ref(0))
    rig.pass()
    assertFalse(thread.savesFiles)
    assertEquals(FileSave.NotPermitted, thread.saveFile("plan.md", "x").await())
    assertEquals(0, rig.host.requestsFor(WRITE).size)
  }

  private companion object {
    const val ITEM = "orchestration.getTurnItem"
    const val WRITE = "projects.writeFile"
  }
}
