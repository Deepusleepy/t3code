package dev.deepu.fast.core.wire

import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.RecordingSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FrameSlicerTest {
  private fun slice(text: String): List<String> = RecordingSink().also { FrameSlicer().slice(text, it) }.frames

  @Test
  fun routesEachFrameByTagWithoutReadingItsBody() {
    assertEquals(listOf("ping"), slice(Golden.wire("framing/ping")))
    assertEquals(listOf("pong"), slice(Golden.wire("framing/pong")))
    assertEquals(listOf("eof"), slice(Golden.wire("framing/eof")))
    assertEquals(listOf("exit 20 {\"_tag\":\"Success\",\"value\":null}"), slice(Golden.wire("framing/stream-end")))
    assertTrue(slice(Golden.wire("framing/defect")).single().startsWith("defect "))
    val chunk = slice(Golden.wire("framing/chunk-snapshot-and-marker")).single()
    assertTrue(chunk.startsWith("chunk 1 [{\"kind\":\"snapshot\""), chunk)
    assertTrue(chunk.endsWith("{\"kind\":\"synchronized\"}]"), chunk)
  }

  @Test
  fun envelopeArrayYieldsEveryFrameInOrder() {
    assertEquals(listOf("pong", "chunk 6 [{\"kind\":\"synchronized\"}]"), slice(Golden.wire("framing/envelope-array")))
    assertEquals(2, slice(Golden.text("framing/envelope-array")).size)
  }

  @Test
  fun everyServerFixtureSlicesWithNoUnknownFrame() {
    var count = 0
    for (entry in Golden.manifest()) {
      if ((entry["direction"] as kotlinx.serialization.json.JsonPrimitive).content != "server") continue
      val name = (entry["name"] as kotlinx.serialization.json.JsonPrimitive).content
      if (name == "detail/trace-stream") continue
      val frames = slice(Golden.wire(name))
      assertTrue(frames.isNotEmpty() && "unknown" !in frames, name)
      count += 1
    }
    assertTrue(count > 100)
  }

  @Test
  fun requestIdMayBeANumberOrAString() {
    assertEquals(listOf("chunk 7 [1]"), slice("""{"values":[1],"requestId":7,"_tag":"Chunk"}"""))
    assertEquals(listOf("chunk 7 [1]"), slice("""{"_tag":"Chunk","requestId":"7","values":[1]}"""))
  }

  @Test
  fun unknownTagIsReportedAndBrokenFramesFault() {
    assertEquals(listOf("unknown", "pong"), slice("""[{"_tag":"Future","x":[1,2]},{"_tag":"Pong"}]"""))
    assertFailsWith<WireFault> { slice("""{"_tag":"Chunk","requestId":"1"}""") }
    assertFailsWith<WireFault> { slice("""{"_tag":"Pong"} extra""") }
  }
}
