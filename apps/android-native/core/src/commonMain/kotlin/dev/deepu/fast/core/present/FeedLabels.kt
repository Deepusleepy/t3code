package dev.deepu.fast.core.present

internal object FeedLabels {
  const val LABEL_MAX_LENGTH = 200

  fun compact(value: String): String = truncate(collapseWhitespace(value), LABEL_MAX_LENGTH)

  fun truncate(value: String, max: Int): String {
    if (value.length <= max) return value
    var end = max - 1
    if (end > 0 && value[end - 1].isHighSurrogate()) end--
    return value.substring(0, end).trimEnd() + "…"
  }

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

  private val MARKDOWN_LINK = Regex("""!?\[([^\]]*)]\((?:\\.|[^\\()]|\((?:\\.|[^\\()])*\))*\)""")

  fun liveThoughtLine(markdown: String): String {
    val heading = extractThoughtHeading(markdown)
    val source = heading ?: if (markdown.length > 4_000) markdown.substring(0, 4_000) else markdown
    val stripped = stripThoughtMarkup(source)
    val text = collapseWhitespace(stripped).trim()
    if (heading != null) return text
    val end = findSentenceEnd(text)
    return if (end < 0) text else text.substring(0, end)
  }

  private fun findSentenceEnd(text: String): Int {
    val len = text.length
    for (i in 0 until len) {
      val c = text[i]
      if (c == '.' || c == '?' || c == '!') {
        var end = i + 1
        if (end < len && isAsciiSentenceCloser(text[end])) end++
        if (end < len && text[end].isWhitespace()) return end
      } else if (c == '。' || c == '！' || c == '？') {
        var end = i + 1
        if (end < len && isCjkSentenceCloser(text[end])) end++
        return end
      }
    }
    return -1
  }

  private fun isAsciiSentenceCloser(c: Char): Boolean = c == '"' || c == '\'' || c == '”' || c == '’' || c == ')'

  private fun isCjkSentenceCloser(c: Char): Boolean = c == '"' || c == '\'' || c == '”' || c == '’' || c == ')' || c == '」' || c == '』'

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
    if (hasLineMarker) s = stripLineMarkers(s)
    if (hasBold) s = s.replace("**", "")
    if (hasBacktick) s = s.replace("`", "")
    if (hasStrike) s = s.replace("~~", "")
    return s
  }

  private fun stripLineMarkers(source: String): String {
    val len = source.length
    var out: StringBuilder? = null
    var lineStart = 0
    var copiedUpTo = 0
    while (lineStart < len) {
      var i = lineStart
      while (i < len && (source[i] == ' ' || source[i] == '\t')) i++
      var markerEnd = -1
      if (i < len) {
        val c = source[i]
        if (c == '#') {
          var h = i
          while (h < len && h - i < 6 && source[h] == '#') h++
          if (h < len && (source[h] == ' ' || source[h] == '\t')) {
            var sp = h
            while (sp < len && (source[sp] == ' ' || source[sp] == '\t')) sp++
            markerEnd = sp
          }
        } else if (c == '-' || c == '*' || c == '+') {
          if (i + 1 < len && (source[i + 1] == ' ' || source[i + 1] == '\t')) {
            var sp = i + 1
            while (sp < len && (source[sp] == ' ' || source[sp] == '\t')) sp++
            markerEnd = sp
          }
        } else if (c in '0'..'9') {
          var d = i
          while (d < len && source[d] in '0'..'9') d++
          if (d + 1 < len && source[d] == '.' && (source[d + 1] == ' ' || source[d + 1] == '\t')) {
            var sp = d + 1
            while (sp < len && (source[sp] == ' ' || source[sp] == '\t')) sp++
            markerEnd = sp
          }
        }
      }
      if (markerEnd > lineStart) {
        val buf = out ?: StringBuilder(len).also { out = it }
        buf.append(source, copiedUpTo, lineStart)
        copiedUpTo = markerEnd
      }
      var nl = source.indexOf('\n', lineStart)
      if (nl < 0) break
      lineStart = nl + 1
    }
    val buf = out ?: return source
    if (copiedUpTo < len) buf.append(source, copiedUpTo, len)
    return buf.toString()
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
    val wordLen = wordEnd - start
    for (shell in SHELLS) {
      if (shell.length == wordLen && command.regionMatches(start, shell, 0, wordLen)) return true
    }
    return false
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
    fastSimpleProgramName(script)?.let { return it }
    val segments = splitCommands(script)
    for (segment in segments) {
      val words = shellWords(segment, 64)
      var index = 0
      while (index < words.size) {
        val word = words[index]
        when {
          word == "!" -> index++
          word.startsWith('>') || word.startsWith('<') || isRedirect(word) -> index += if (word.length <= 2 && !word.endsWith("&1")) 2 else 1
          isAssignment(word) -> index++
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

  private fun fastSimpleProgramName(script: String): String? {
    val len = script.length
    if (len == 0) return null
    var end = 0
    var lastSep = -1
    while (end < len) {
      val c = script[end]
      if (c.isWhitespace()) break
      if (c == '\'' || c == '"' || c == '\\' || c == ';' || c == '|' || c == '&' || c == '(' || c == ')' || c == '#' || c == '=' || c == '<' || c == '>') return null
      if (c == '/') lastSep = end
      end++
    }
    if (end == 0) return null
    val first = if (end == len) script else script.substring(0, end)
    if (first == "!" || first in WRAPPERS || first in SETUP_COMMANDS || first == "if" || first == "then" || first == "fi") return null
    val name = if (lastSep < 0) first else first.substring(lastSep + 1)
    return name.ifEmpty { null }
  }

  private fun isRedirect(word: String): Boolean =
    word.length >= 2 && word[0] in '0'..'9' && (word[1] == '<' || word[1] == '>')

  private fun isAssignment(word: String): Boolean {
    val eq = word.indexOf('=')
    if (eq <= 0) return false
    val first = word[0]
    if (!(first in 'A'..'Z' || first in 'a'..'z' || first == '_')) return false
    for (i in 1 until eq) {
      val c = word[i]
      if (!(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_')) return false
    }
    return true
  }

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
}
