package dev.deepu.fast.core.testing

/** Fixtures the presentation tests and benchmarks share. Every value is deterministic. */
object PresentFixtures {
  /**
   * A 20 KB assistant reply in about 70 blocks: paragraphs of 200 to 400 chars with inline marks,
   * headings, two lists, one table and three code fences, the longest 1.8 KB.
   */
  val richReply: String by lazy { buildRichReply() }

  private val words =
    listOf(
      "projection", "cursor", "snapshot", "sequence", "sqlite", "transaction", "websocket", "deflate", "coroutine", "dispatcher",
      "reducer", "checkpoint", "subagent", "markdown", "segment", "ledger", "reconcile", "outbox", "session", "protocol", "latency",
      "throughput", "payload", "compaction", "deferred", "anchor", "ordinal", "watermark", "eviction", "liveness", "heartbeat",
      "handshake", "serializer", "allocation", "buffer", "viewport", "scroll", "composer", "approval", "request", "lineage",
      "settled", "archived", "boundary", "invariant", "manifest", "digest", "fallback", "the", "a", "and", "so", "then", "of",
    )

  private class Lcg(private var state: Long) {
    fun next(bound: Int): Int {
      state = state * 6364136223846793005L + 1442695040888963407L
      return ((state ushr 33) % bound).toInt()
    }
  }

  private fun sentence(random: Lcg, chars: Int): String =
    buildString(chars + 32) {
      while (length < chars) {
        if (isNotEmpty()) append(' ')
        val word = words[random.next(words.size)]
        when (random.next(23)) {
          0 -> append("**").append(word).append("**")
          1 -> append('`').append(word).append("()`")
          2 -> append('*').append(word).append('*')
          3 -> append('[').append(word).append("](https://example.invalid/").append(word).append(')')
          else -> append(word)
        }
      }
      append('.')
      set(0, get(0).uppercaseChar())
    }

  private fun fence(random: Lcg, chars: Int): String =
    buildString(chars + 64) {
      append("```kotlin\n")
      var line = 0
      while (length < chars) {
        val name = words[random.next(words.size)]
        append("fun ").append(name).append(line).append("(value: Int): Int = value * ").append(random.next(97)).append(" + ").append(line).append('\n')
        line++
      }
      append("```")
    }

  private fun buildRichReply(): String {
    val random = Lcg(20_261_216L)
    val blocks = ArrayList<String>(72)
    var heading = 0
    for (index in 0 until 64) {
      when (index) {
        0, 11, 23, 35, 47, 58 -> blocks += "## Section ${++heading}: " + words[random.next(words.size)]
        8 -> blocks += fence(random, 1_800)
        19 -> blocks += (1..5).joinToString("\n") { "- " + sentence(random, 50 + random.next(30)) }
        29 -> blocks += "| Stage | Owner | Budget | Note |\n| --- | --- | --- | --- |\n" + (1..5).joinToString("\n") { "| ${words[random.next(words.size)]} | ${words[random.next(words.size)]} | ${random.next(900)} us | ${sentence(random, 30)} |" }
        40 -> blocks += fence(random, 900)
        52 -> blocks += (1..5).joinToString("\n") { "$it. " + sentence(random, 50 + random.next(30)) }
        61 -> blocks += fence(random, 500)
        else -> blocks += sentence(random, 200 + random.next(160))
      }
    }
    while (blocks.sumOf { it.length + 2 } < 20_000) blocks += sentence(random, 200 + random.next(160))
    return blocks.joinToString("\n\n")
  }
}
