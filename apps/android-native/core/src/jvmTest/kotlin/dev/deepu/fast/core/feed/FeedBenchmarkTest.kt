package dev.deepu.fast.core.feed

import dev.deepu.fast.core.markdown.MarkdownParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedBenchmarkTest {
  private fun timeMicros(block: () -> Unit): Double {
    val start = System.nanoTime()
    block()
    return (System.nanoTime() - start) / 1_000.0
  }

  private fun report(label: String, samples: List<Double>) {
    val sorted = samples.sorted()
    println(
      "feed-bench %-28s median %9.1f µs  p90 %9.1f µs  min %9.1f µs  (n=%d)"
        .format(label, sorted[sorted.size / 2], sorted[(sorted.size * 9) / 10], sorted.first(), sorted.size),
    )
  }

  @Test
  fun benchmarkFeedDerivationAndMarkdown() {
    val thread = SyntheticThread(turns = 300, liveTail = true)
    assertEquals(3_000, thread.size)
    val input = thread.input()

    val full = List(15) { timeMicros { DefaultFeedDeriver().derive(input, null) } }.drop(5)
    report("full derive 3000 items", full)

    val deriver = DefaultFeedDeriver()
    var output = deriver.derive(input, null)
    repeat(200) { output = deriver.derive(thread.appendToTail(" tok"), output) }
    val deltas = List(200) { index ->
      val next = thread.appendToTail(if (index % 25 == 0) "\n\nNew paragraph" else " word")
      timeMicros { output = deriver.derive(next, output) }
    }
    report("tail delta re-derive", deltas)

    val longRun = SyntheticThread(turns = 200, liveTail = true, liveRunExtraCommands = 1_000)
    assertEquals(3_000, longRun.size)
    val longDeriver = DefaultFeedDeriver()
    var longOutput = longDeriver.derive(longRun.input(), null)
    repeat(200) { longOutput = longDeriver.derive(longRun.appendToTail(" tok"), longOutput) }
    val longDeltas = List(200) { index ->
      val next = longRun.appendToTail(if (index % 25 == 0) "\n\nNew paragraph" else " word")
      timeMicros { longOutput = longDeriver.derive(next, longOutput) }
    }
    report("tail delta, 1000-item live run", longDeltas)

    val reply = buildString {
      var section = 0
      while (length < 20_000) {
        append("## Section $section\n\nThis paragraph has **bold**, *italic*, `code`, and a [link](https://example.com/$section).\n\n")
        append("- item one with `inline`\n- item two\n  - nested item\n- [x] done task\n\n")
        append("```kotlin\nfun section$section(value: Int): String {\n  val doubled = value * 2 // comment\n  return \"v=\$doubled\"\n}\n```\n\n")
        append("| Name | Value |\n| --- | ---: |\n| alpha | $section |\n| beta | ${section * 2} |\n\n")
        section++
      }
    }
    assertTrue(reply.length >= 20_000)
    repeat(20) { MarkdownParser.parse(reply) }
    report("markdown parse 20 KB", List(30) { timeMicros { MarkdownParser.parse(reply) } })

    var document = MarkdownParser.parse(reply.substring(0, 100), null)
    val streamed = List(200) { step ->
      val end = minOf(reply.length, 100 + (step + 1) * 99)
      val text = reply.substring(0, end)
      timeMicros { document = MarkdownParser.parse(text, document) }
    }
    report("markdown streaming append", streamed)
    assertEquals(MarkdownParser.parse(document.text), document.blocks)
  }
}
