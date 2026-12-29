package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.lane.wire.CommandOutputFrame
import dev.deepu.fast.core.wire.JsonWriter
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a host may send in one body, made to grow as it is read. Everything allocated on the way counts, kept or not. */
class HostileOutputTest {
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun <T> within(label: String, block: () -> T): T {
    val id = Thread.currentThread().id
    val before = mx.getThreadAllocatedBytes(id)
    val result = block()
    val used = (mx.getThreadAllocatedBytes(id) - before) / (1024.0 * 1024)
    assertTrue(used <= LIMIT_MB, "$label allocated %.1f MB".format(used))
    return result
  }

  private fun fill(piece: String) = piece.repeat(HOST_LIMIT / piece.length)

  private fun outputs() =
    mapOf(
      "cursor far right" to fill("\u001b[9999C") + "x",
      "a far column on every line" to fill("\u001b[9999Gx\n"),
      "a far column on every row of the screen" to fill("\u001b[99999Gx\u001b[B"),
      "blanks inserted before text" to "x" + fill("\r\u001b[99999@"),
      "a character repeated" to fill("x\u001b[99999b"),
      "rows inserted" to fill("\u001b[99L\u001b[4000Gx"),
      "marks on one letter" to "a" + fill("\u0301"),
      "marks on every letter" to fill("e\u0301\u0302"),
      "one endless line" to fill("x"),
      "one endless wide line rewritten" to fill("完") + fill("\r完\u001b[60000G成"),
      "a string that never ends" to "ok\n\u001bP" + fill("q"),
      "lines alone" to fill("\n"),
    )

  @Test
  fun commandOutputCannotGrowPastItsBounds() {
    for ((label, output) in outputs()) {
      val item = """{"id":"i1","type":"command_execution","status":"failed","output":${JsonWriter.quote(output)}}"""
      val body = within("read once: $label") { assertNotNull(ItemBodyReader.read(item)).body }
      assertTrue(body.chars <= 1_500_000, "$label kept ${body.chars}")
      val live = within("live: $label") {
        LiveOutput().also { live ->
          output.chunked(16_000).forEachIndexed { index, chunk ->
            live.apply(CommandOutputFrame(if (index == 0) "replace" else "append", chunk, truncated = false, running = true))
            if (live.changed()) live.shown()
          }
        }
      }
      assertTrue(live.whole().chars <= 200_000, "$label held ${live.whole().chars}")
    }
  }

  @Test
  fun jsonWhoseLayoutWouldBeFarLongerThanItselfStaysOnItsLine() {
    val nested = "[".repeat(250) + "1,".repeat(120_000) + "1" + "]".repeat(250)
    val wide = "[".repeat(200) + List(100_000) { "0" }.joinToString(",") + "]".repeat(200)
    for ((label, json) in mapOf("nested" to nested, "wide" to wide)) {
      val asText = """{"id":"i1","type":"dynamic_tool","status":"completed","output":${JsonWriter.quote(json)}}"""
      val asValue = """{"id":"i1","type":"dynamic_tool","status":"completed","output":$json}"""
      for (item in listOf(asText, asValue)) {
        val section = within(label) { assertNotNull(ItemBodyReader.read(item)).body.section(SectionKind.Output)!! }
        assertEquals(json, section.lines.text)
        assertEquals(Cut.None, section.cut)
      }
    }
  }

  private companion object {
    const val HOST_LIMIT = 256 * 1024
    const val LIMIT_MB = 48
  }
}
