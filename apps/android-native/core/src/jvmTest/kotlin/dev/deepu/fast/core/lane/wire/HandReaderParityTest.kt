package dev.deepu.fast.core.lane.wire

import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.newthread.Launcher
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The two replies read by hand for speed read exactly what the generated readers read, on the generator's own fixtures, so a new pick cannot be missed silently. */
class HandReaderParityTest {
  @Test
  fun theLiveConfigReadMatchesTheGeneratedReader() {
    for (name in listOf("plain/HostConfig", "plain/HostConfig.pruned")) {
      val text = Golden.text(name)
      val generated = HostConfig.read(JsonReader(text))
      val info = WireSession.readConfig(JsonReader(text))
      assertEquals(generated, assertNotNull(info.config, name).getOrThrow(), name)
      assertEquals(generated.environment.environmentId.value, info.environmentId, name)
    }
  }

  @Test
  fun theLaunchReplyReadMatchesTheGeneratedReaderAndKeepsTheProjection() {
    val full = Golden.text("plain/Launched")
    val (thread, projection) = Launcher.readLaunched(JsonReader(full))
    assertEquals(Launched.read(JsonReader(full)).threadId, thread)
    assertNotNull(projection)
    val pruned = Golden.text("plain/Launched.pruned")
    val (prunedThread, none) = Launcher.readLaunched(JsonReader(pruned))
    assertEquals(Launched.read(JsonReader(pruned)).threadId, prunedThread)
    assertNull(none)
  }
}
