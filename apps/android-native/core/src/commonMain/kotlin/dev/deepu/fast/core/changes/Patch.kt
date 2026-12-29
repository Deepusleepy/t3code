package dev.deepu.fast.core.changes

import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.files.SourceText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class Side { Old, New }

data class PatchLine(val old: Int?, val new: Int?, val index: Int) {
  fun number(side: Side) = if (side == Side.Old) old else new
}

data class Hunk(val header: String, val lines: List<PatchLine>)

enum class Omission { Binary, Truncated, Missing, NoText }

class Patch(
  val path: String,
  val previous: String?,
  val deleted: Boolean,
  val hunks: List<Hunk>,
  val source: SourceText,
  val omission: Omission?,
  val index: String?,
) {
  val rows = SourceRows.unwrapped(source)
  val bytes = 512 + (path.length + previous.orEmpty().length + source.text.length) * 4 +
    hunks.sumOf { 160 + it.header.length * 4 + it.lines.size * 80 }

  fun sameContent(other: Patch) = path == other.path && previous == other.previous && deleted == other.deleted &&
    index == other.index && omission == other.omission && hunks == other.hunks && source.text == other.source.text
}

internal class PatchBudget {
  private var chars = 1_048_576
  private var lines = 32_000
  private var files = 1_000
  var truncated = false
    private set

  fun takeFile(): Boolean {
    if (files-- > 0) return true
    truncated = true
    return false
  }

  suspend fun parse(text: String, hint: String? = null): List<Patch> {
    if (text.isBlank()) return emptyList()
    val result = mutableListOf<Patch>()
    var file: FileReader? = null
    var start = 0
    val context = currentCoroutineContext()
    while (start < text.length) {
      context.ensureActive()
      val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
      val length = end - start
      chars -= length + 1
      if (chars < 0 || --lines < 0 || length > 16_384) {
        truncated = true
        file?.cut = true
        break
      }
      val line = text.substring(start, end).removeSuffix("\r")
      start = end + 1
      if (line == "[truncated]") {
        truncated = true
        file?.cut = true
        break
      }
      if (line.startsWith("diff --git ") || (line.startsWith("--- ") && file?.finished == true)) {
        file?.let { result += it.build() }
        file = null
      }
      if (file == null) {
        if (line.isEmpty()) continue
        if (!takeFile()) break
        file = FileReader(hint)
      }
      file.accept(line)
    }
    file?.let { result += it.build() }
    if (result.any { it.omission == Omission.Truncated }) truncated = true
    return result
  }
}

private val headerPattern = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*""")

private class FileReader(hint: String?) {
  private var before: String? = null
  private var after = hint
  private var deleted = false
  private var binary = false
  private var metadata = false
  private var invalid = false
  private var index: String? = null
  private var old = 0
  private var new = 0
  private var oldLeft = 0
  private var newLeft = 0
  private val hunks = mutableListOf<Hunk>()
  private var rows = mutableListOf<PatchLine>()
  private val text = StringBuilder()
  private var count = 0
  var cut = false
  val finished get() = hunks.isNotEmpty() && oldLeft == 0 && newLeft == 0

  fun accept(line: String) {
    if (binary || invalid) return
    when {
      line.startsWith("@@") -> {
        if (oldLeft != 0 || newLeft != 0) cut = true
        val groups = headerPattern.matchEntire(line)?.groupValues
        if (groups == null) {
          invalid = true
          return
        }
        old = groups[1].toIntOrNull() ?: -1
        oldLeft = groups[2].ifEmpty { "1" }.toIntOrNull() ?: -1
        new = groups[3].toIntOrNull() ?: -1
        newLeft = groups[4].ifEmpty { "1" }.toIntOrNull() ?: -1
        if (old < 0 || new < 0 || oldLeft < 0 || newLeft < 0 || old > Int.MAX_VALUE - oldLeft || new > Int.MAX_VALUE - newLeft ||
          old == 0 && oldLeft > 0 || new == 0 && newLeft > 0) invalid = true
        rows = mutableListOf()
        hunks += Hunk(line, rows)
      }
      line.startsWith("\\ No newline") -> Unit
      hunks.isNotEmpty() -> {
        if (line.isEmpty() && finished) return
        val sign = line.firstOrNull()
        if (sign != ' ' && sign != '+' && sign != '-') {
          invalid = true
          return
        }
        val left = if (sign == '+') null else old++
        val right = if (sign == '-') null else new++
        if (left != null) oldLeft--
        if (right != null) newLeft--
        if (oldLeft < 0 || newLeft < 0) invalid = true
        rows += PatchLine(left, right, count++)
        text.append(line, 1, line.length).append('\n')
      }
      line.startsWith("diff --git ") -> {
        val paths = line.removePrefix("diff --git ")
        val split = if (paths.startsWith('"')) paths.indexOf("\" ") + 1 else paths.indexOf(" b/").takeIf { it >= 0 } ?: paths.indexOf(" \"b/")
        if (split > 0) {
          before = gitPath(paths.take(split)).removePrefix("a/")
          after = gitPath(paths.drop(split + 1)).removePrefix("b/")
        }
      }
      line.startsWith("--- ") -> before = gitPath(line.drop(4).substringBefore('\t')).takeUnless { it == "/dev/null" }?.removePrefix("a/")
      line.startsWith("+++ ") -> {
        val target = gitPath(line.drop(4).substringBefore('\t'))
        deleted = target == "/dev/null"
        after = if (deleted) before else target.removePrefix("b/")
      }
      line.startsWith("rename from ") || line.startsWith("copy from ") -> before = gitPath(line.substringAfter("from "))
      line.startsWith("rename to ") || line.startsWith("copy to ") -> {
        after = gitPath(line.substringAfter("to "))
        metadata = true
      }
      line.startsWith("deleted file mode ") -> { deleted = true; metadata = true }
      line.startsWith("new file mode ") || line.startsWith("new mode ") -> metadata = true
      line.startsWith("index ") -> index = line.drop(6).substringBefore(' ')
      line.startsWith("Binary files ") || line == "GIT binary patch" -> binary = true
    }
  }

  fun build(): Patch {
    val path = after ?: before.orEmpty()
    val omission = when {
      binary -> Omission.Binary
      cut || oldLeft > 0 || newLeft > 0 -> Omission.Truncated
      invalid || path.isBlank() || hunks.isEmpty() && !metadata -> Omission.Missing
      hunks.isEmpty() -> Omission.NoText
      else -> null
    }
    return Patch(path, before?.takeUnless { it == path }, deleted, if (omission == null) hunks else emptyList(),
      SourceText(if (omission == null) text.toString() else ""), omission, index)
  }
}

private fun gitPath(raw: String): String {
  if (!raw.startsWith('"') || !raw.endsWith('"') || raw.length < 2) return raw
  val bytes = raw.substring(1, raw.lastIndex).encodeToByteArray()
  var read = 0
  var written = 0
  while (read < bytes.size) {
    val byte = bytes[read++]
    if (byte.toInt() != 92 || read == bytes.size) {
      bytes[written++] = byte
      continue
    }
    val escaped = bytes[read++].toInt().toChar()
    val octal = if (escaped in '0'..'3' && read + 1 < bytes.size) bytes.decodeToString(read - 1, read + 2).toIntOrNull(8) else null
    if (octal != null) read += 2
    bytes[written++] = (octal ?: when (escaped) {
      't' -> 9
      'n' -> 10
      'r' -> 13
      'a' -> 7
      'b' -> 8
      'v' -> 11
      'f' -> 12
      else -> escaped.code
    }).toByte()
  }
  return bytes.decodeToString(0, written)
}
