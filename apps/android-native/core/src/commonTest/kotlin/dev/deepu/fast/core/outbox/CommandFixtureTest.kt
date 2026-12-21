package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
