package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.CodeToken

object CodeHighlighter {
  const val MAX_HIGHLIGHT_CHARS = 64 * 1024

  private class WordTable(words: Array<String>) {
    private val mask: Int
    private val keys: Array<String?>
    val maxLen: Int
    val minLen: Int

    init {
      var cap = 16
      while (cap < words.size * 2) cap = cap shl 1
      mask = cap - 1
      keys = arrayOfNulls(cap)
      var minL = Int.MAX_VALUE
      var maxL = 0
      for (w in words) {
        if (w.length < minL) minL = w.length
        if (w.length > maxL) maxL = w.length
        var slot = hash(w, 0, w.length) and mask
        while (keys[slot] != null) slot = (slot + 1) and mask
        keys[slot] = w
      }
      minLen = minL
      maxLen = maxL
    }

    fun contains(source: String, start: Int, end: Int): Boolean {
      val len = end - start
      if (len < minLen || len > maxLen) return false
      var slot = hash(source, start, end) and mask
      while (true) {
        val candidate = keys[slot] ?: return false
        if (candidate.length == len && matchesExact(source, start, candidate)) return true
        slot = (slot + 1) and mask
      }
    }

    fun containsLower(source: String, start: Int, end: Int): Boolean {
      val len = end - start
      if (len < minLen || len > maxLen) return false
      var slot = hashLower(source, start, end) and mask
      while (true) {
        val candidate = keys[slot] ?: return false
        if (candidate.length == len && matchesLower(source, start, candidate)) return true
        slot = (slot + 1) and mask
      }
    }

    private fun hash(s: String, start: Int, end: Int): Int {
      var h = 0
      for (i in start until end) h = 31 * h + s[i].code
      return h xor (h ushr 16)
    }

    private fun hashLower(s: String, start: Int, end: Int): Int {
      var h = 0
      for (i in start until end) {
        val c = s[i]
        val lc = if (c in 'A'..'Z') (c.code + 32) else c.code
        h = 31 * h + lc
      }
      return h xor (h ushr 16)
    }

    private fun matchesExact(source: String, start: Int, candidate: String): Boolean {
      for (i in 0 until candidate.length) {
        if (source[start + i] != candidate[i]) return false
      }
      return true
    }

    private fun matchesLower(source: String, start: Int, candidate: String): Boolean {
      for (i in 0 until candidate.length) {
        val c = source[start + i]
        val lc = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        if (lc != candidate[i]) return false
      }
      return true
    }

    companion object {
      val EMPTY = WordTable(emptyArray())

      fun fromSpaceSeparated(source: String): WordTable =
        if (source.isEmpty()) EMPTY else WordTable(source.split(' ').filter { it.isNotEmpty() }.toTypedArray())

      fun of(vararg words: String): WordTable = if (words.isEmpty()) EMPTY else WordTable(arrayOf(*words))
    }
  }

  private val DEFAULT_CONSTANTS = WordTable.of("true", "false", "null")

  private class Language(
    val keywords: WordTable,
    val constants: WordTable = DEFAULT_CONSTANTS,
    val lineComment1: String? = "//",
    val lineComment2: String? = null,
    val blockStart: String? = "/*",
    val blockEnd: String? = "*/",
    val doubleQuote: Boolean = true,
    val singleQuote: Boolean = true,
    val backtickQuote: Boolean = false,
    val tripleQuotes: Boolean = false,
    val capitalizedTypes: Boolean = true,
    val variables: Boolean = false,
    val caseInsensitiveKeywords: Boolean = false,
    val rubyQuestionIdent: Boolean = false,
  ) {
    val line1First: Char = lineComment1?.get(0) ?: '\u0000'
    val line2First: Char = lineComment2?.get(0) ?: '\u0000'
    val blockFirst: Char = blockStart?.get(0) ?: '\u0000'
  }

  private const val C_FAMILY =
    "auto break case char const continue default do double else enum extern float for goto if inline int long " +
      "register return short signed sizeof static struct switch typedef union unsigned void volatile while"

  private val kotlin by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "abstract annotation as break by catch class companion const constructor continue crossinline data do else enum " +
          "external final finally for fun get if import in infix init inline inner interface internal is lateinit noinline " +
          "object open operator out override package private protected public reified return sealed set super suspend " +
          "tailrec this throw try typealias val value var vararg when where while",
      ),
      tripleQuotes = true,
    )
  }
  private val java by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "abstract assert boolean break byte case catch char class const continue default do double else enum extends " +
          "final finally float for goto if implements import instanceof int interface long native new package private " +
          "protected public record return short static strictfp super switch synchronized this throw throws transient " +
          "try var void volatile while yield",
      ),
    )
  }
  private val javascript by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "abstract as async await break case catch class const continue debugger declare default delete do else enum " +
          "export extends finally for from function get if implements import in instanceof interface keyof let module " +
          "namespace new of private protected public readonly return satisfies set static super switch this throw try " +
          "type typeof var void while with yield",
      ),
      constants = WordTable.of("true", "false", "null", "undefined", "NaN", "Infinity"),
      backtickQuote = true,
    )
  }
  private val python by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "and as assert async await break class continue def del elif else except finally for from global if import in " +
          "is lambda match case nonlocal not or pass raise return try while with yield self",
      ),
      constants = WordTable.of("True", "False", "None"),
      lineComment1 = "#",
      blockStart = null,
      blockEnd = null,
      tripleQuotes = true,
    )
  }
  private val go by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "break case chan const continue default defer else fallthrough for func go goto if import interface map package " +
          "range return select struct switch type var",
      ),
      constants = WordTable.of("true", "false", "nil", "iota"),
      backtickQuote = true,
    )
  }
  private val rust by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut " +
          "pub ref return self Self static struct super trait type unsafe use where while",
      ),
      constants = WordTable.of("true", "false", "None", "Some", "Ok", "Err"),
    )
  }
  private val swift by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "actor associatedtype async await break case catch class continue default defer deinit do else enum extension " +
          "fallthrough fileprivate for func guard if import in init inout internal is let open operator private " +
          "protocol public repeat rethrows return self Self static struct subscript super switch throw throws try var where while",
      ),
      constants = WordTable.of("true", "false", "nil"),
      tripleQuotes = true,
    )
  }
  private val c by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated("$C_FAMILY #include #define #ifdef #ifndef #endif #pragma"),
      constants = WordTable.of("true", "false", "NULL", "nullptr"),
    )
  }
  private val cpp by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "$C_FAMILY bool catch class constexpr delete explicit friend mutable namespace new noexcept operator private " +
          "protected public template this throw try typename using virtual override final #include #define #pragma",
      ),
      constants = WordTable.of("true", "false", "NULL", "nullptr"),
    )
  }
  private val csharp by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "abstract as async await base bool break byte case catch char class const continue decimal default delegate do " +
          "double else enum event explicit extern finally fixed float for foreach get if implicit in int interface " +
          "internal is lock long namespace new object operator out override params private protected public readonly " +
          "record ref return sealed set short static string struct switch this throw try typeof uint ulong using var " +
          "virtual void volatile while yield",
      ),
    )
  }
  private val ruby by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "alias and begin break case class def defined? do else elsif end ensure for if in module next not or redo " +
          "rescue retry return self super then undef unless until when while yield require attr_accessor",
      ),
      constants = WordTable.of("true", "false", "nil"),
      lineComment1 = "#",
      blockStart = null,
      blockEnd = null,
      rubyQuestionIdent = true,
    )
  }
  private val php by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "abstract and as break case catch class clone const continue declare default do echo else elseif empty extends " +
          "final finally fn for foreach function global if implements include instanceof interface isset list match " +
          "namespace new or print private protected public readonly require return static switch throw trait try use var while yield",
      ),
      lineComment1 = "//",
      lineComment2 = "#",
      variables = true,
    )
  }
  private val shell by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "if then else elif fi case esac for while until do done in function return exit local export readonly unset " +
          "source alias set shift break continue echo cd",
      ),
      constants = WordTable.EMPTY,
      lineComment1 = "#",
      blockStart = null,
      blockEnd = null,
      capitalizedTypes = false,
      variables = true,
    )
  }
  private val sql by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated(
        "select from where insert into values update set delete create table index view drop alter add column primary " +
          "key foreign references join left right inner outer full cross on group by order having limit offset as and or " +
          "not null is in exists between like distinct union all case when then else end with returning default unique " +
          "begin commit rollback transaction pragma integer text real blob",
      ),
      lineComment1 = "--",
      capitalizedTypes = false,
      caseInsensitiveKeywords = true,
    )
  }
  private val json by lazy(LazyThreadSafetyMode.NONE) {
    Language(WordTable.EMPTY, singleQuote = false, capitalizedTypes = false)
  }
  private val yaml by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.EMPTY,
      constants = WordTable.of("true", "false", "null", "yes", "no", "on", "off"),
      lineComment1 = "#",
      blockStart = null,
      blockEnd = null,
      capitalizedTypes = false,
    )
  }
  private val toml by lazy(LazyThreadSafetyMode.NONE) {
    Language(WordTable.EMPTY, lineComment1 = "#", blockStart = null, blockEnd = null, capitalizedTypes = false)
  }
  private val css by lazy(LazyThreadSafetyMode.NONE) {
    Language(
      WordTable.fromSpaceSeparated("@media @import @keyframes @font-face !important"),
      constants = WordTable.EMPTY,
      lineComment1 = null,
      capitalizedTypes = false,
    )
  }

  private fun languageFor(key: String): Language? =
    when (key) {
      "kotlin", "kt", "kts", "gradle" -> kotlin
      "java", "scala", "groovy" -> java
      "javascript", "js", "jsx", "mjs", "cjs", "typescript", "ts", "tsx", "mts", "cts" -> javascript
      "python", "py", "python3" -> python
      "go", "golang" -> go
      "rust", "rs" -> rust
      "swift" -> swift
      "c", "h", "objc", "objective-c" -> c
      "cpp", "c++", "cc", "cxx", "hpp", "hh" -> cpp
      "csharp", "cs", "c#" -> csharp
      "ruby", "rb" -> ruby
      "php" -> php
      "bash", "sh", "shell", "zsh", "console", "shellscript", "fish", "powershell", "ps1" -> shell
      "sql", "sqlite", "postgres", "postgresql", "mysql" -> sql
      "json", "jsonc", "json5" -> json
      "yaml", "yml" -> yaml
      "toml", "ini" -> toml
      "css", "scss", "less" -> css
      else -> null
    }

  private fun isMarkupKey(key: String): Boolean =
    key == "html" || key == "xml" || key == "svg" || key == "vue" || key == "svelte"

  fun supports(language: String?): Boolean {
    if (language == null) return false
    val key = language.lowercase()
    return key == "diff" || key == "patch" || isMarkupKey(key) || languageFor(key) != null
  }

  fun highlight(language: String?, code: String): List<CodeSpan> {
    if (language == null || code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) return emptyList()
    val key = language.lowercase()
    if (key == "diff" || key == "patch") return highlightDiff(code)
    if (isMarkupKey(key)) return highlightMarkup(code)
    val spec = languageFor(key) ?: return emptyList()
    return lex(code, spec)
  }

  private fun highlightDiff(code: String): List<CodeSpan> {
    val spans = ArrayList<CodeSpan>()
    var start = 0
    val length = code.length
    while (start < length) {
      val nl = code.indexOf('\n', start)
      val newline = if (nl < 0) length else nl
      if (newline > start) {
        val c0 = code[start]
        val token =
          when {
            (c0 == '+' && code.startsWith("+++", start)) || (c0 == '-' && code.startsWith("---", start)) -> CodeToken.Type
            c0 == '+' -> CodeToken.String
            c0 == '-' -> CodeToken.Keyword
            c0 == '@' && code.startsWith("@@", start) -> CodeToken.Function
            else -> null
          }
        if (token != null) spans.add(CodeSpan(start, newline, token))
      }
      start = newline + 1
    }
    return spans
  }

  private fun highlightMarkup(code: String): List<CodeSpan> {
    val spans = ArrayList<CodeSpan>()
    var index = 0
    val length = code.length
    while (index < length) {
      if (code[index] == '<') {
        if (code.startsWith("<!--", index)) {
          val close = code.indexOf("-->", index + 4)
          val end = if (close < 0) length else close + 3
          spans.add(CodeSpan(index, end, CodeToken.Comment))
          index = end
          continue
        }
        var nameStart = index + 1
        if (nameStart < length && (code[nameStart] == '/' || code[nameStart] == '!' || code[nameStart] == '?')) nameStart++
        var nameEnd = nameStart
        while (nameEnd < length) {
          val c = code[nameEnd]
          if (isAsciiIdPart(c) || c == '-' || c == ':' || c == '.' || (c.code >= 128 && c.isLetterOrDigit())) nameEnd++ else break
        }
        if (nameEnd > nameStart) spans.add(CodeSpan(nameStart, nameEnd, CodeToken.Keyword))
        index = nameEnd
        while (index < length && code[index] != '>') {
          val char = code[index]
          if (char == '"' || char == '\'') {
            val close = code.indexOf(char, index + 1)
            val end = if (close < 0) length else close + 1
            spans.add(CodeSpan(index, end, CodeToken.String))
            index = end
          } else if (isAsciiLetter(char) || (char.code >= 128 && char.isLetter())) {
            val start = index
            while (index < length) {
              val c = code[index]
              if (isAsciiIdPart(c) || c == '-' || c == ':' || (c.code >= 128 && c.isLetterOrDigit())) index++ else break
            }
            spans.add(CodeSpan(start, index, CodeToken.Constant))
          } else {
            index++
          }
        }
        index++
      } else {
        index++
      }
    }
    return spans
  }

  private val ASCII_ID_START =
    BooleanArray(128).apply {
      for (c in 'a'..'z') this[c.code] = true
      for (c in 'A'..'Z') this[c.code] = true
      this['_'.code] = true
    }

  private val ASCII_ID_PART =
    BooleanArray(128).apply {
      for (c in 'a'..'z') this[c.code] = true
      for (c in 'A'..'Z') this[c.code] = true
      for (c in '0'..'9') this[c.code] = true
      this['_'.code] = true
    }

  private fun isAsciiLetter(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z')

  private fun isAsciiIdPart(c: Char): Boolean = c.code < 128 && ASCII_ID_PART[c.code]

  private fun isIdentStart(c: Char, dollarAllowed: Boolean): Boolean {
    val code = c.code
    if (code < 128) return ASCII_ID_START[code] || (dollarAllowed && code == '$'.code)
    return c.isLetter()
  }

  private fun isIdentPart(c: Char, dollarAllowed: Boolean): Boolean {
    val code = c.code
    if (code < 128) return ASCII_ID_PART[code] || (dollarAllowed && code == '$'.code)
    return c.isLetterOrDigit()
  }

  private fun lex(code: String, spec: Language): List<CodeSpan> {
    val length = code.length
    val spans = ArrayList<CodeSpan>(minOf(256, (length ushr 4) + 8))
    val dollarAllowed = !spec.variables
    val l1 = spec.lineComment1
    val l1c = spec.line1First
    val l2 = spec.lineComment2
    val l2c = spec.line2First
    val bs = spec.blockStart
    val bsc = spec.blockFirst
    val be = spec.blockEnd
    val keywords = spec.keywords
    val constants = spec.constants
    var index = 0
    while (index < length) {
      val char = code[index]
      if (char == ' ' || char == '\n' || char == '\t' || char == '\r') {
        index++
        continue
      }
      if (char == l1c && l1 != null && code.startsWith(l1, index) && (l1 != "#" || index == 0 || !isIdentPartOrDigit(code[index - 1]))) {
        val nl = code.indexOf('\n', index)
        val end = if (nl < 0) length else nl
        if (end > index) spans.add(CodeSpan(index, end, CodeToken.Comment))
        index = end
        continue
      }
      if (char == l2c && l2 != null && code.startsWith(l2, index) && (l2 != "#" || index == 0 || !isIdentPartOrDigit(code[index - 1]))) {
        val nl = code.indexOf('\n', index)
        val end = if (nl < 0) length else nl
        if (end > index) spans.add(CodeSpan(index, end, CodeToken.Comment))
        index = end
        continue
      }
      if (char == bsc && bs != null && code.startsWith(bs, index)) {
        val close = code.indexOf(be!!, index + bs.length)
        val end = if (close < 0) length else close + be.length
        if (end > index) spans.add(CodeSpan(index, end, CodeToken.Comment))
        index = end
        continue
      }
      if ((char == '"' && spec.doubleQuote) || (char == '\'' && spec.singleQuote) || (char == '`' && spec.backtickQuote)) {
        val end = scanString(code, index, length, char, spec.tripleQuotes)
        if (end > index) spans.add(CodeSpan(index, end, CodeToken.String))
        index = end
        continue
      }
      if ((char in '0'..'9') || (char == '.' && index + 1 < length && code[index + 1] in '0'..'9')) {
        if (index == 0 || !isIdentPart(code[index - 1], dollarAllowed)) {
          val end = scanNumber(code, index, length)
          if (end > index) spans.add(CodeSpan(index, end, CodeToken.Number))
          index = end
          continue
        }
      }
      if (spec.variables && char == '$' && index + 1 < length) {
        val next = code[index + 1]
        if (next == '{') {
          val close = code.indexOf('}', index + 1)
          val end = if (close < 0) length else close + 1
          spans.add(CodeSpan(index, end, CodeToken.Constant))
          index = end
          continue
        } else if (isIdentStart(next, false)) {
          var end = index + 2
          while (end < length && isIdentPart(code[end], false)) end++
          spans.add(CodeSpan(index, end, CodeToken.Constant))
          index = end
          continue
        }
      }
      if (isIdentStart(char, dollarAllowed) || ((char == '@' || char == '#') && index + 1 < length && isIdentStart(code[index + 1], dollarAllowed))) {
        var end = index + 1
        while (end < length) {
          val c = code[end]
          if (isIdentPart(c, dollarAllowed) || (spec.rubyQuestionIdent && c == '?')) end++ else break
        }
        val token =
          when {
            keywords.contains(code, index, end) || (spec.caseInsensitiveKeywords && keywords.containsLower(code, index, end)) -> CodeToken.Keyword
            constants.contains(code, index, end) -> CodeToken.Constant
            char == '@' -> CodeToken.Type
            nextNonSpaceIsParen(code, end, length) -> CodeToken.Function
            spec.capitalizedTypes && char.isUpperCase() && hasLowerCase(code, index + 1, end) -> CodeToken.Type
            else -> null
          }
        if (token != null) spans.add(CodeSpan(index, end, token))
        index = end
        continue
      }
      index++
    }
    return spans
  }

  private fun isIdentPartOrDigit(c: Char): Boolean {
    val code = c.code
    if (code < 128) return (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')
    return c.isLetterOrDigit()
  }

  private fun hasLowerCase(code: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
      val c = code[i]
      if (c in 'a'..'z' || (c.code >= 128 && c.isLowerCase())) return true
    }
    return false
  }

  private fun nextNonSpaceIsParen(code: String, from: Int, length: Int): Boolean {
    var i = from
    while (i < length && code[i] == ' ') i++
    return i < length && code[i] == '('
  }

  private fun scanString(code: String, start: Int, length: Int, quote: Char, tripleQuotes: Boolean): Int {
    if (tripleQuotes && start + 2 < length && code[start + 1] == quote && code[start + 2] == quote) {
      var i = start + 3
      while (i + 2 < length) {
        if (code[i] == quote && code[i + 1] == quote && code[i + 2] == quote) return i + 3
        i++
      }
      return length
    }
    var index = start + 1
    while (index < length) {
      val char = code[index]
      if (char == '\\') {
        index += 2
        continue
      }
      if (char == quote) return index + 1
      if (char == '\n' && quote != '`') return index
      index++
    }
    return length
  }

  private fun scanNumber(code: String, start: Int, length: Int): Int {
    var index = start
    if (index + 1 < length && code[index] == '0') {
      val c1 = code[index + 1]
      if (c1 == 'x' || c1 == 'X' || c1 == 'b') index += 2
    }
    while (index < length) {
      val c = code[index]
      if (c == '.') {
        if (index + 1 >= length || code[index + 1] !in '0'..'9') break
        index++
      } else if (isAsciiIdPart(c) || (c.code >= 128 && c.isLetterOrDigit())) {
        index++
      } else {
        break
      }
    }
    return index
  }
}
