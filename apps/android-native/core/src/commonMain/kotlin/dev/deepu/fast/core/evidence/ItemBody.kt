package dev.deepu.fast.core.evidence

/** How a line of evidence reads: a patch's added or removed line, a hunk or file heading, or a quieter note. */
enum class LineTone { Plain, Added, Removed, Hunk, Heading, Muted }

/** Text split into lines once, so a view draws any window of it without scanning the rest. */
class TextLines internal constructor(val text: String, private val starts: IntArray, private val tones: ByteArray?) {
  val count: Int
    get() = starts.size

  fun line(index: Int): String {
    val start = starts[index]
    var end = if (index + 1 < starts.size) starts[index + 1] - 1 else lastEnd
    if (end > start && text[end - 1] == '\r') end--
    return text.substring(start, end)
  }

  private val lastEnd: Int
    get() = if (text.endsWith('\n')) text.length - 1 else text.length

  /** The line that holds the character at [offset]. */
  fun lineAt(offset: Int): Int {
    var low = 0
    var high = starts.size - 1
    while (low < high) {
      val mid = (low + high + 1) ushr 1
      if (starts[mid] <= offset) low = mid else high = mid - 1
    }
    return low
  }

  fun startOf(index: Int): Int = if (index < starts.size) starts[index] else text.length

  val toned: Boolean
    get() = tones != null

  fun tone(index: Int): LineTone = if (tones == null) LineTone.Plain else TONES[tones[index].toInt()]

  /** Lines [from] until [to] joined, as a reader would copy them. */
  fun slice(from: Int, to: Int): String {
    if (from >= to) return ""
    val end = if (to < starts.size) starts[to] - 1 else lastEnd
    return text.substring(starts[from], end.coerceAtLeast(starts[from]))
  }

  companion object {
    private val TONES = LineTone.entries
    val Empty = TextLines("", IntArray(0), null)

    fun of(text: String, tone: ((String, Int, Int) -> LineTone)? = null): TextLines {
      if (text.isEmpty()) return Empty
      var count = 1
      for (i in text.indices) if (text[i] == '\n' && i + 1 < text.length) count++
      val starts = IntArray(count)
      var at = 1
      for (i in text.indices) if (text[i] == '\n' && i + 1 < text.length) starts[at++] = i + 1
      val tones =
        tone?.let { classify ->
          ByteArray(count) { index ->
            val end = if (index + 1 < count) starts[index + 1] - 1 else if (text.endsWith('\n')) text.length - 1 else text.length
            classify(text, starts[index], end).ordinal.toByte()
          }
        }
      return TextLines(text, starts, tones)
    }
  }
}

enum class SectionKind {
  /** What a command or tool printed or returned. */
  Output,

  /** A unified diff. */
  Patch,

  /** Search hits, one heading per file or page. */
  Results,

  /** The arguments a tool was called with. */
  Input,

  /** Why the item failed, in the host's words. */
  Error,
}

enum class Cut {
  None,

  /** The host sent only the start; the rest stayed on the host. */
  Host,

  /** Only the newest output is kept; earlier lines are not shown. */
  Earlier,
}

/** How many lines, and characters of each, an entry shows before it is opened in full. */
const val GLANCE_LINES = 16
const val GLANCE_LINE_CHARS = 240

/** [count] is how many lines there are. A [partial] section's [lines] are only its last ones, drawn as they are; [EvidenceHandle.whole] has the rest. */
class BodySection(val kind: SectionKind, val lines: TextLines, val cut: Cut = Cut.None, val count: Int = lines.count, val partial: Boolean = false)

/** Everything an item's row can show beyond its label. [viewedImage] is the path of an image the tool looked at. */
class ItemBody(val sections: List<BodySection>, val viewedImage: String? = null) {
  val isEmpty: Boolean
    get() = sections.all { it.lines.count == 0 } && viewedImage == null

  val chars: Int
    get() = sections.sumOf { it.lines.text.length } + (viewedImage?.length ?: 0)

  /** The body as plain text, sections apart by a blank line. */
  fun copyText(): String =
    buildString(chars + sections.size * 2) {
      for (section in sections) {
        if (section.lines.count == 0) continue
        if (isNotEmpty()) append("\n\n")
        append(section.lines.text.trimEnd('\n'))
      }
      viewedImage?.let {
        if (isNotEmpty()) append("\n\n")
        append(it)
      }
    }

  fun section(kind: SectionKind): BodySection? = sections.firstOrNull { it.kind == kind }

  companion object {
    val Empty = ItemBody(emptyList())
  }
}
