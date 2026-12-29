package dev.deepu.fast.core.lane.wire

import dev.deepu.fast.core.newthread.LaunchReply
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The reply read by hand for speed reads exactly what the generated reader reads, on the generator's own fixtures, so a new pick cannot be missed silently. */
class HandReaderParityTest {
  @Test
  fun theLaunchReplyReadMatchesTheGeneratedReaderAndKeepsTheProjection() {
    val full = Golden.text("plain/Launched")
    val reply = LaunchReply.read(JsonReader(full))
    assertEquals(Launched.read(JsonReader(full)).threadId, reply.threadId)
    assertNotNull(reply.first)
    val pruned = Golden.text("plain/Launched.pruned")
    val bare = LaunchReply.read(JsonReader(pruned))
    assertEquals(Launched.read(JsonReader(pruned)).threadId, bare.threadId)
    assertNull(bare.first)
  }
}
