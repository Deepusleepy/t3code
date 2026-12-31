package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.jsonObject

class CommandFixtureTest {
  @Test
  fun theVisitBuilderWritesTheContractEncoding() {
    val built = CommandWire.visit("cmd-visit-1", ThreadId("t-visit"), isoInstant(1_797_321_600_000))
    assertEquals(Golden.json("commands/thread.visit-opened"), WireJson.parseToJsonElement(built))
  }

  @Test
  fun theQueueControlsWriteTheContractEncoding() {
    assertEquals(Golden.json("commands/queue.resume"), WireJson.parseToJsonElement(CommandWire.control(ControlCommand.ResumeQueue(ThreadId("t1")), "cmd-resume-1")))
    assertEquals(Golden.json("commands/queued-run.cancel"), WireJson.parseToJsonElement(CommandWire.control(ControlCommand.CancelQueued(ThreadId("t1"), RunId("r2")), "cmd-cancel-1")))
  }

  @Test
  fun aSteerAsksTheHostForTheDeliveryUpstreamAsksFor() {
    val asked = Golden.json("commands/send-mode-1").jsonObject.getValue("payload").jsonObject
    val written = WireJson.parseToJsonElement(CommandWire.message(MessageCommand(ThreadId("t1"), "Hello", emptyList(), SendMode.SteerNow), "cm1", "mm1")).jsonObject
    assertEquals(asked - "modelSelection", written.toMap())
  }

  @Test
  fun changesToTheQueueWriteTheContractEncodingAndAreReadBackAfterARestart() {
    val thread = ThreadId("t1")
    val queued = RunId("r2")
    val image = AttachmentRef("image", "a1", "one.png", "image/png", 12)
    val fixtures =
      mapOf(
        "queued-run.start" to ControlCommand.SendQueued(thread, queued, null),
        "queued-message.promote-to-steer" to ControlCommand.SendQueued(thread, queued, RunId("r1")),
        "queued-run.reorder-before" to ControlCommand.MoveQueued(thread, queued, RunId("r1")),
        "queued-run.reorder-last" to ControlCommand.MoveQueued(thread, queued, null),
        "queued-run.edit-text" to ControlCommand.EditQueued(thread, queued, "Say \"hi\"", null),
        "queued-run.edit-attachments" to ControlCommand.EditQueued(thread, queued, "Look", listOf(image)),
      )
    for ((name, command) in fixtures) {
      val written = CommandWire.control(command, "cmd-queue-1")
      assertEquals(Golden.json("commands/$name"), WireJson.parseToJsonElement(written), name)
      assertEquals(command, CommandWire.readControl(written, "cmd-queue-1"), name)
    }
  }

  @Test
  fun queuedSkillAndBackgroundRefusalsRetainTheirCodesThroughStorage() {
    for (code in listOf(SKILL_REQUIRES_NEW_TURN, BACKGROUND_WORK_RUNNING)) {
      val json = """{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2DispatchCommandError","code":"$code"}}]}"""
      val failure = RpcFrames.parseExitValue(JsonReader(json), { error("expected refusal") }, { it })
      val outcome = dispatchOutcome { throw RpcFailed(CommandWire.DISPATCH, failure) } as DispatchOutcome.Refused
      assertEquals(code, outcome.code)
      val receipt = ReceiptStatus.Rejected(outcome.reason, outcome.code)
      assertEquals(receipt, ReceiptStatus.Rejected.read(receipt.stored()))
    }
  }
}
