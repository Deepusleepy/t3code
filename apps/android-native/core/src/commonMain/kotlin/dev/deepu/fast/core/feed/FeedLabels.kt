package dev.deepu.fast.core.feed

import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.RunFoldRow
import kotlin.math.roundToLong

object FeedLabels {
  const val LABEL_MAX_LENGTH = 200

  fun runFold(row: RunFoldRow, nowEpochMs: Long): String {
    val start = row.startedAtEpochMs
    val end = if (row.kind == FoldKind.Working) nowEpochMs else row.endedAtEpochMs
    val duration = if (start != null && end != null) formatDuration(end - start) else null
    return when (row.kind) {
      FoldKind.Working -> if (duration != null) "Working for $duration" else "Working"
      FoldKind.Worked -> if (duration != null) "Worked for $duration" else "Worked"
      FoldKind.Stopped -> if (duration != null) "You stopped after $duration" else "You stopped this response"
      FoldKind.Continued -> if (duration != null) "Continued for $duration" else "Continued"
      FoldKind.Pending -> "Pending"
    }
  }

  fun formatDuration(durationMs: Long): String {
    if (durationMs < 0) return "0ms"
    if (durationMs < 1_000) return "${maxOf(1L, durationMs)}ms"
    if (durationMs < 10_000) {
      val tenths = (durationMs / 100.0).roundToLong()
      return if (tenths % 10 == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    val totalSeconds = (durationMs / 1_000.0).roundToLong()
    if (totalSeconds < 60) return "${totalSeconds}s"
    val hours = totalSeconds / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    if (hours == 0L) return "${minutes}m ${seconds}s"
    if (minutes > 0) return "${hours}h ${minutes}m ${seconds}s"
    return if (seconds > 0) "${hours}h ${seconds}s" else "${hours}h"
  }

  fun compact(value: String): String = truncate(collapseWhitespace(value), LABEL_MAX_LENGTH)

  fun truncate(value: String, max: Int): String = if (value.length <= max) value else value.substring(0, max - 1).trimEnd() + "…"

  fun collapseWhitespace(value: String): String {
    val len = value.length
    if (len == 0) return ""
    var clean = len <= LABEL_MAX_LENGTH + 32 && !value[0].isWhitespace() && !value[len - 1].isWhitespace()
    if (clean) {
      var prevSpace = false
      for (i in 0 until len) {
        val c = value[i]
        if (c == ' ') {
          if (prevSpace) {
            clean = false
            break
          }
          prevSpace = true
        } else if (c <= ' ' || c.isWhitespace()) {
          clean = false
          break
        } else {
          prevSpace = false
        }
      }
      if (clean) return value
    }
    val out = StringBuilder(minOf(len, LABEL_MAX_LENGTH + 64))
    var pendingSpace = false
    for (i in 0 until len) {
      val char = value[i]
      if (char.isWhitespace()) {
        pendingSpace = out.isNotEmpty()
        continue
      }
      if (pendingSpace) out.append(' ')
      pendingSpace = false
      out.append(char)
      if (out.length > LABEL_MAX_LENGTH + 32) break
    }
    return out.toString()
  }

  fun joinClauses(items: List<String>): String =
    when (items.size) {
      0 -> ""
      1 -> items[0]
      2 -> "${items[0]} and ${items[1]}"
      else -> items.dropLast(1).joinToString(", ") + ", and " + items.last()
    }

  fun plural(count: Int, one: String, other: String): String = if (count == 1) one else other

  private val THOUGHT_HEADING = Regex("""^\s*\*\*([^*\r\n]+)\*\*[ \t]*\r?(?:\n|$)""")
  private val MARKDOWN_LINK = Regex("""!?\[([^\]]*)]\((?:\\.|[^\\()]|\((?:\\.|[^\\()])*\))*\)""")
  private val LINE_MARKER = Regex("""(?m)^[ \t]*(?:#{1,6}|[-*+]|\d+\.)[ \t]+""")
  private val SENTENCE_END = Regex("""[.?!]["'”’)]?(?=\s)|[。！？]["'”’）」』]?""")

  fun liveThoughtLine(markdown: String): String {
    val heading = extractThoughtHeading(markdown)
    val source = heading ?: if (markdown.length > 4_000) markdown.substring(0, 4_000) else markdown
    val stripped = stripThoughtMarkup(source)
    val text = collapseWhitespace(stripped).trim()
    if (heading != null) return text
    val end = SENTENCE_END.find(text) ?: return text
    return text.substring(0, end.range.last + 1)
  }

  private fun extractThoughtHeading(markdown: String): String? {
    val len = markdown.length
    var i = 0
    while (i < len && markdown[i].isWhitespace()) i++
    if (i + 4 >= len || markdown[i] != '*' || markdown[i + 1] != '*') return null
    val start = i + 2
    var j = start
    while (j < len) {
      val c = markdown[j]
      if (c == '*' || c == '\r' || c == '\n') break
      j++
    }
    if (j == start || j + 1 >= len || markdown[j] != '*' || markdown[j + 1] != '*') return null
    var tail = j + 2
    while (tail < len && (markdown[tail] == ' ' || markdown[tail] == '\t')) tail++
    if (tail < len && markdown[tail] == '\r') tail++
    if (tail < len && markdown[tail] != '\n') return null
    return markdown.substring(start, j)
  }

  private fun stripThoughtMarkup(source: String): String {
    var hasLink = false
    var hasLineMarker = false
    var hasBold = false
    var hasBacktick = false
    var hasStrike = false
    for (i in 0 until source.length) {
      when (source[i]) {
        '[' -> hasLink = true
        '#', '-', '*', '+' -> {
          hasLineMarker = true
          if (source[i] == '*') hasBold = true
        }
        '.' -> hasLineMarker = true
        '`' -> hasBacktick = true
        '~' -> hasStrike = true
      }
    }
    var s = source
    if (hasLink) s = s.replace(MARKDOWN_LINK, "$1")
    if (hasLineMarker) s = s.replace(LINE_MARKER, "")
    if (hasBold) s = s.replace("**", "")
    if (hasBacktick) s = s.replace("`", "")
    if (hasStrike) s = s.replace("~~", "")
    return s
  }

  fun commandDisplayText(command: String): String {
    val trimmed = command.trim()
    return unwrapShell(trimmed) ?: trimmed
  }

  private val SHELLS = setOf("bash", "zsh", "sh", "dash", "fish", "ksh")

  private fun mayStartWithShell(command: String): Boolean {
    val len = command.length
    if (len < 2) return false
    var wordEnd = 0
    var lastSlash = -1
    while (wordEnd < len) {
      val c = command[wordEnd]
      if (c.isWhitespace()) break
      if (c == '\'' || c == '"' || c == '\\') return true
      if (c == '/') lastSlash = wordEnd
      wordEnd++
    }
    val start = lastSlash + 1
    val wLen = wordEnd - start
    if (wLen !in 2..4) return false
    return when (wLen) {
      2 -> command[start] == 's' && command[start + 1] == 'h'
      3 ->
        (command[start] == 'z' || command[start] == 'k') && command[start + 1] == 's' && command[start + 2] == 'h'
      4 ->
        (command[start] == 'b' && command[start + 1] == 'a' && command[start + 2] == 's' && command[start + 3] == 'h') ||
          (command[start] == 'd' && command[start + 1] == 'a' && command[start + 2] == 's' && command[start + 3] == 'h') ||
          (command[start] == 'f' && command[start + 1] == 'i' && command[start + 2] == 's' && command[start + 3] == 'h')
      else -> false
    }
  }

  private fun unwrapShell(command: String): String? {
    if (!mayStartWithShell(command)) return null
    val words = shellWords(command, 8)
    if (words.isEmpty()) return null
    val shell = words[0].substringAfterLast('/')
    if (shell !in SHELLS) return null
    var index = 1
    while (index < words.size) {
      val word = words[index]
      if (!word.startsWith('-')) return null
      if (word.endsWith('c') && !word.startsWith("--")) {
        return words.getOrNull(index + 1)
      }
      if (word == "-O" || word == "-o" || word == "--emulate") index++
      index++
    }
    return null
  }

  private val SETUP_COMMANDS = setOf("cd", "pushd", "popd", "source", ".", "export", "set", "unset", "alias", "true", ":", "shopt")
  private val WRAPPERS = setOf("sudo", "env", "nohup", "time", "timeout", "nice", "command", "builtin", "exec", "xargs", "stdbuf")

  fun commandProgramName(command: String): String? {
    val script = commandDisplayText(command)
    val segments = splitCommands(script)
    for (segment in segments) {
      val words = shellWords(segment, 64)
      var index = 0
      while (index < words.size) {
        val word = words[index]
        when {
          word == "!" -> index++
          word.startsWith('>') || word.startsWith('<') || word.matches(REDIRECT) -> index += if (word.length <= 2 && !word.endsWith("&1")) 2 else 1
          ASSIGNMENT.matches(word) -> index++
          word in WRAPPERS -> {
            index++
            while (index < words.size && words[index].startsWith('-')) {
              val flag = words[index]
              index++
              if ((flag == "-u" || flag == "-n" || flag == "-g") && index < words.size) index++
            }
            if (word == "timeout" && index < words.size && words[index].first().isDigit()) index++
          }
          else -> break
        }
      }
      val program = words.getOrNull(index) ?: continue
      if (program in SETUP_COMMANDS || program == "if" || program == "then" || program == "fi") continue
      val name = program.substringAfterLast('/').substringAfterLast('\\').replace("\\", "")
      if (name.isEmpty()) continue
      return name
    }
    return null
  }

  private val REDIRECT = Regex("""\d?[<>].*""")
  private val ASSIGNMENT = Regex("""[A-Za-z_][A-Za-z0-9_]*=.*""")

  private fun splitCommands(script: String): List<String> {
    val out = ArrayList<String>()
    val current = StringBuilder()
    var quote = ' '
    var depth = 0
    var index = 0
    while (index < script.length) {
      val char = script[index]
      if (quote != ' ') {
        current.append(char)
        if (char == quote) quote = ' '
        index++
        continue
      }
      when {
        char == '\'' || char == '"' -> {
          quote = char
          current.append(char)
        }
        char == '(' -> {
          depth++
          current.append(char)
        }
        char == ')' -> {
          depth--
          current.append(char)
        }
        char == '#' && (current.isEmpty() || current.last().isWhitespace()) && depth == 0 -> {
          while (index < script.length && script[index] != '\n') index++
          continue
        }
        depth == 0 && (char == '\n' || char == ';' || char == '|' || char == '&') -> {
          if (current.isNotBlank()) out.add(current.toString().trim())
          current.setLength(0)
        }
        else -> current.append(char)
      }
      index++
    }
    if (current.isNotBlank()) out.add(current.toString().trim())
    return out
  }

  private fun shellWords(text: String, limit: Int): List<String> {
    val words = ArrayList<String>()
    val current = StringBuilder()
    var inWord = false
    var quote = ' '
    var index = 0
    while (index < text.length && words.size < limit) {
      val char = text[index]
      if (quote != ' ') {
        if (char == quote) {
          quote = ' '
        } else {
          current.append(char)
        }
        index++
        continue
      }
      when {
        char == '\'' || char == '"' -> {
          quote = char
          inWord = true
        }
        char == '\\' && index + 1 < text.length -> {
          current.append(text[index + 1])
          inWord = true
          index++
        }
        char.isWhitespace() -> {
          if (inWord) words.add(current.toString())
          current.setLength(0)
          inWord = false
        }
        else -> {
          current.append(char)
          inWord = true
        }
      }
      index++
    }
    if (inWord && words.size < limit) words.add(current.toString())
    return words
  }

  private val SUBAGENT_PREFIX = Regex("^Subagent:\\s*", RegexOption.IGNORE_CASE)
  private val ROOT_AGENT_PATH = Regex("^/root/(?:[^/]+/)*([^/]+)/?$")
  private val NAME_SEPARATORS = Regex("[_\\s]+")

  fun formatSubagentTitle(title: String): String {
    val display = title.replace(SUBAGENT_PREFIX, "")
    val match = ROOT_AGENT_PATH.find(display) ?: return display
    val name = match.groupValues[1].replace(NAME_SEPARATORS, " ").trim()
    return name.split(' ').joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }.ifEmpty { display }
  }

  fun formatTokens(count: Long): String =
    when {
      count >= 1_000_000 -> trimDecimal(count / 1_000_000.0) + "M"
      count >= 1_000 -> trimDecimal(count / 1_000.0) + "K"
      else -> count.toString()
    }

  private fun trimDecimal(value: Double): String {
    val tenths = (value * 10).roundToLong()
    return if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
  }
}
