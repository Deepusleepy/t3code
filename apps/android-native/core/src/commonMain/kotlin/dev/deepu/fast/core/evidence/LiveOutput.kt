package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.lane.wire.CommandOutputFrame

/**
 * A command's output as its frames arrive. [shown] costs what a glance shows, however much came
 * before; [whole] writes out every line held.
 */
internal class LiveOutput(maxChars: Int = HOST_TAIL_CHARS) {
  private val terminal = TerminalText(maxChars)
  private var truncated = false
  private var tail: TerminalTail? = null
  private var tailCut = Cut.None

  private val cut: Cut
    get() = if (truncated || terminal.dropped) Cut.Earlier else Cut.None

  fun apply(frame: CommandOutputFrame) {
    if (frame.kind == "replace") {
      terminal.clear()
      truncated = false
    }
    terminal.append(frame.text)
    truncated = truncated || frame.truncated
  }

  /** Whether [shown] would differ from the last time this was asked. */
  fun changed(): Boolean {
    val now = terminal.tail(GLANCE_LINES, GLANCE_LINE_CHARS)
    if (now == tail && cut == tailCut) return false
    tail = now
    tailCut = cut
    return true
  }

  fun shown(): ItemBody {
    val tail = tail ?: return ItemBody.Empty
    if (tail.count == 0) return ItemBody.Empty
    return ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(tail.text), tailCut, tail.count, tail.count > GLANCE_LINES || tail.shortened)))
  }

  fun whole(): ItemBody {
    val text = terminal.text()
    return if (text.isBlank()) ItemBody.Empty else ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(text), cut)))
  }

  private companion object {
    const val HOST_TAIL_CHARS = 64 * 1024
  }
}
