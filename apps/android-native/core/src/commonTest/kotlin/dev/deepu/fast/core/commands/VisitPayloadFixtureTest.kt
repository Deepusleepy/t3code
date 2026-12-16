package dev.deepu.fast.core.commands

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals

class VisitPayloadFixtureTest {
  @Test
  fun theOldVisitBuilderWritesExactlyTheCapturedFixture() {
    val built = CommandPayloads.visit("cmd-visit-1", ThreadId("t-visit"), "2026-12-15T08:00:00.000Z")
    assertEquals(Golden.text("commands/thread.visit-old-builder").trim(), built.toString())
  }

  @Test
  fun theNewVisitBuilderWritesTheSameObject() {
    val built = CommandWire.visit("cmd-visit-1", ThreadId("t-visit"), isoInstant(1_797_321_600_000))
    assertEquals(Golden.text("commands/thread.visit-old-builder").trim(), built)
  }
}
