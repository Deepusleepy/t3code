package dev.deepu.fast.core.feed

import dev.deepu.fast.core.markdown.CodeHighlighter
import dev.deepu.fast.core.markdown.MarkdownParser
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedBenchmarkTest {
  @Volatile private var sink: Long = 0L

  private val threadMx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun allocBytes(): Long = threadMx.getThreadAllocatedBytes(Thread.currentThread().id)

  private data class Sample(val micros: Double, val bytes: Long)

  private inline fun measure(block: () -> Long): Sample {
    val b0 = allocBytes()
    val t0 = System.nanoTime()
    sink = sink xor block()
    val dt = (System.nanoTime() - t0) / 1_000.0
    val db = (allocBytes() - b0).coerceAtLeast(0L)
    return Sample(dt, db)
  }

  private fun report(label: String, samples: List<Sample>) {
    val times = samples.map { it.micros }.sorted()
    val allocs = samples.map { it.bytes }.sorted()
    println(
      "feed-bench %-32s median %9.1f µs  p90 %9.1f µs  min %9.1f µs  alloc %9.1f KB  (n=%d)"
        .format(
          label,
          times[times.size / 2],
          times[(times.size * 9) / 10],
          times.first(),
          allocs[allocs.size / 2] / 1024.0,
          samples.size,
        ),
    )
  }

  private fun kotlinCode(targetBytes: Int): String = buildString {
    var i = 0
    while (length < targetBytes) {
      append("class Worker$i(private val count: Int) {\n")
      append("  // compute result for batch $i\n")
      append("  fun process(items: List<String>): Int {\n")
      append("    var total = 0\n")
      append("    for (item in items) {\n")
      append("      if (item.isNotEmpty() && count > 0) total += item.length * 2\n")
      append("    }\n")
      append("    return total\n")
      append("  }\n}\n\n")
      i++
    }
  }

  @Test
  fun benchmarkFeedDerivationAndMarkdown() {
    val thread = SyntheticThread(turns = 300, liveTail = true)
    assertEquals(3_000, thread.size)
    val input = thread.input()

    val rawItems = input.visible.map { it.item }
    repeat(30) {
      var acc = 0L
      for (it in rawItems) acc += TurnItemDecoder.decode(it).header.ordinal
      sink = sink xor acc
    }
    report(
      "turn-item decode 3000",
      List(20) {
        measure {
          var acc = 0L
          for (it in rawItems) acc += TurnItemDecoder.decode(it).header.ordinal
          acc
        }
      },
    )

    val stamps = List(1_000) { "2026-12-15T08:${"%02d".format(it % 60)}:${"%02d".format((it * 7) % 60)}.123Z" }
    repeat(100) {
      var acc = 0L
      for (s in stamps) acc += IsoInstant.parseEpochMs(s) ?: 0L
      sink = sink xor acc
    }
    report(
      "iso-instant parse 1000",
      List(30) {
        measure {
          var acc = 0L
          for (s in stamps) acc += IsoInstant.parseEpochMs(s) ?: 0L
          acc
        }
      },
    )

    repeat(10) { sink = sink xor DefaultFeedDeriver().derive(input, null).rows.size.toLong() }
    val full = List(15) { measure { DefaultFeedDeriver().derive(input, null).rows.size.toLong() } }
    report("full derive 3000 items", full)

    val warmupThread = SyntheticThread(turns = 50, liveTail = true)
    val warmupDeriver = DefaultFeedDeriver()
    var warmupOut = warmupDeriver.derive(warmupThread.input(), null)
    repeat(1_500) { warmupOut = warmupDeriver.derive(warmupThread.appendToTail(" tok"), warmupOut) }
    sink = sink xor warmupOut.rows.last().revision

    val deriver = DefaultFeedDeriver()
    var output = deriver.derive(input, null)
    repeat(200) { output = deriver.derive(thread.appendToTail(" tok"), output) }
    val deltas = List(200) { index ->
      val next = thread.appendToTail(if (index % 25 == 0) "\n\nNew paragraph" else " word")
      measure {
        output = deriver.derive(next, output)
        output.rows.last().revision
      }
    }
    report("tail delta re-derive", deltas)

    val longRun = SyntheticThread(turns = 200, liveTail = true, liveRunExtraCommands = 1_000)
    assertEquals(3_000, longRun.size)
    val longDeriver = DefaultFeedDeriver()
    var longOutput = longDeriver.derive(longRun.input(), null)
    repeat(200) { longOutput = longDeriver.derive(longRun.appendToTail(" tok"), longOutput) }
    val longDeltas = List(200) { index ->
      val next = longRun.appendToTail(if (index % 25 == 0) "\n\nNew paragraph" else " word")
      measure {
        longOutput = longDeriver.derive(next, longOutput)
        longOutput.rows.last().revision
      }
    }
    report("tail delta, 1000-item live run", longDeltas)

    val reply = buildString {
      var section = 0
      while (length < 20_000) {
        append("## Section $section\n\nThis paragraph has **bold**, *italic*, `code`, and a [link](https://example.com/$section).\n\n")
        append("Plain paragraph without any inline formatting at all, just ordinary prose describing what changed in module $section.\n\n")
        append("- item one with `inline`\n- item two\n  - nested item\n- [x] done task\n\n")
        append("```kotlin\nfun section$section(value: Int): String {\n  val doubled = value * 2 // comment\n  return \"v=\$doubled\"\n}\n```\n\n")
        append("| Name | Value |\n| --- | ---: |\n| alpha | $section |\n| beta | ${section * 2} |\n\n")
        section++
      }
    }
    assertTrue(reply.length >= 20_000)
    repeat(50) { sink = sink xor MarkdownParser.parse(reply).size.toLong() }
    report("markdown parse 20 KB rich", List(30) { measure { MarkdownParser.parse(reply).size.toLong() } })

    val plainMd = "Ordinary prose line in a response without markdown tokens or urls.\n\n".repeat(300)
    repeat(50) { sink = sink xor MarkdownParser.parse(plainMd).size.toLong() }
    report("markdown parse 20 KB plain", List(30) { measure { MarkdownParser.parse(plainMd).size.toLong() } })

    var document = MarkdownParser.parse(reply.substring(0, 100), null)
    repeat(100) { step ->
      val end = minOf(reply.length, 100 + (step + 1) * 99)
      document = MarkdownParser.parse(reply.substring(0, end), document)
    }
    document = MarkdownParser.parse(reply.substring(0, 100), null)
    val streamed = List(200) { step ->
      val end = minOf(reply.length, 100 + (step + 1) * 99)
      val text = reply.substring(0, end)
      measure {
        document = MarkdownParser.parse(text, document)
        document.blocks.size.toLong()
      }
    }
    report("markdown streaming append", streamed)
    assertEquals(MarkdownParser.parse(document.text), document.blocks)

    val wideHeader = "|a\\|b".repeat(2_000) + "|"
    val wideDelim = "|---".repeat(2_000) + "|"
    val wideTable = "$wideHeader\n$wideDelim"
    repeat(10) { sink = sink xor MarkdownParser.parse(wideTable).size.toLong() }
    report("markdown wide table 2000 cols", List(10) { measure { MarkdownParser.parse(wideTable).size.toLong() } })

    val code = kotlinCode(20_000)
    repeat(50) { sink = sink xor CodeHighlighter.highlight("kotlin", code).size.toLong() }
    report("code highlight 20 KB kotlin", List(30) { measure { CodeHighlighter.highlight("kotlin", code).size.toLong() } })
    println("feed-bench blackhole=$sink")
  }
}
