package t3.perf.core

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.node.Node
import org.commonmark.parser.Parser

/** Shared commonmark parser (thread-safe once built). */
object Markdown {
  val parser: Parser = Parser.builder().extensions(listOf(StrikethroughExtension.create())).build()

  fun blocks(text: String): List<Node> {
    val doc = parser.parse(text)
    val out = ArrayList<Node>()
    var child = doc.firstChild
    while (child != null) {
      val next = child.next
      child.unlink()
      out += child
      child = next
    }
    return out
  }
}

/**
 * Markdown for text that only grows (a streaming reply). Blocks that end before the last blank
 * line outside a code fence are parsed once and never again; each update re-parses only the tail.
 * Link reference definitions do not carry across that boundary, which agent replies do not use.
 */
class StreamingMarkdown {
  private val stable = ArrayList<Node>()
  private var stableEnd = 0
  private var text = ""
  var tail: List<Node> = emptyList()
    private set
  /** Characters parsed by the last [update], to show the cost stays bounded by the tail. */
  var lastParsedChars = 0
    private set

  val stableBlocks: List<Node> get() = stable

  fun update(newText: String) {
    if (!newText.startsWith(text.substring(0, stableEnd))) {
      // Not an append (an edit or a resync): start over.
      stable.clear(); stableEnd = 0
    }
    text = newText
    val boundary = stableBoundary(newText, stableEnd)
    var parsed = 0
    if (boundary > stableEnd) {
      stable += Markdown.blocks(newText.substring(stableEnd, boundary))
      parsed += boundary - stableEnd
      stableEnd = boundary
    }
    val tailText = newText.substring(stableEnd)
    tail = if (tailText.isBlank()) emptyList() else Markdown.blocks(tailText)
    parsed += tailText.length
    lastParsedChars = parsed
  }

  companion object {
    /** The offset just past the last blank line at or after [from] that is outside a code fence. */
    fun stableBoundary(text: String, from: Int): Int {
      var inFence = false
      var fenceMarker = ""
      var lineStart = from
      var lastBoundary = from
      var previousBlank = false
      while (lineStart < text.length) {
        val nl = text.indexOf('\n', lineStart)
        if (nl == -1) break // the last line is unfinished: never stable
        val line = text.substring(lineStart, nl)
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
          val marker = trimmed.take(3)
          if (!inFence) { inFence = true; fenceMarker = marker } else if (marker == fenceMarker) inFence = false
        }
        val blank = line.isBlank()
        if (!inFence && blank && !previousBlank) lastBoundary = nl + 1
        previousBlank = blank
        lineStart = nl + 1
      }
      return lastBoundary
    }
  }
}
