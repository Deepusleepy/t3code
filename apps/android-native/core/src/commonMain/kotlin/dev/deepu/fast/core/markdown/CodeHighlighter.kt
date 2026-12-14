package dev.deepu.fast.core.markdown

import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.CodeToken

object CodeHighlighter {
  const val MAX_HIGHLIGHT_CHARS = 64 * 1024

  private class Language(
    val keywords: Set<String>,
    val constants: Set<String> = setOf("true", "false", "null"),
    val lineComments: List<String> = listOf("//"),
    val blockComment: kotlin.Pair<String, String>? = "/*" to "*/",
    val quotes: String = "\"'",
    val tripleQuotes: Boolean = false,
    val capitalizedTypes: Boolean = true,
    val variables: Boolean = false,
  )

  private fun words(source: String): Set<String> = source.split(' ').filter { it.isNotEmpty() }.toHashSet()

  private val C_FAMILY =
    "auto break case char const continue default do double else enum extern float for goto if inline int long " +
      "register return short signed sizeof static struct switch typedef union unsigned void volatile while"

  private val kotlin =
    Language(
      words(
        "abstract annotation as break by catch class companion const constructor continue crossinline data do else enum " +
          "external final finally for fun get if import in infix init inline inner interface internal is lateinit noinline " +
          "object open operator out override package private protected public reified return sealed set super suspend " +
          "tailrec this throw try typealias val value var vararg when where while",
      ),
      quotes = "\"'",
      tripleQuotes = true,
    )
  private val java =
    Language(
      words(
        "abstract assert boolean break byte case catch char class const continue default do double else enum extends " +
          "final finally float for goto if implements import instanceof int interface long native new package private " +
          "protected public record return short static strictfp super switch synchronized this throw throws transient " +
          "try var void volatile while yield",
      ),
    )
  private val javascript =
    Language(
      words(
        "abstract as async await break case catch class const continue debugger declare default delete do else enum " +
          "export extends finally for from function get if implements import in instanceof interface keyof let module " +
          "namespace new of private protected public readonly return satisfies set static super switch this throw try " +
          "type typeof var void while with yield",
      ),
      constants = setOf("true", "false", "null", "undefined", "NaN", "Infinity"),
      quotes = "\"'`",
    )
  private val python =
    Language(
      words(
        "and as assert async await break class continue def del elif else except finally for from global if import in " +
          "is lambda match case nonlocal not or pass raise return try while with yield self",
      ),
      constants = setOf("True", "False", "None"),
      lineComments = listOf("#"),
      blockComment = null,
      tripleQuotes = true,
    )
  private val go =
    Language(
      words(
        "break case chan const continue default defer else fallthrough for func go goto if import interface map package " +
          "range return select struct switch type var",
      ),
      constants = setOf("true", "false", "nil", "iota"),
      quotes = "\"'`",
    )
  private val rust =
    Language(
      words(
        "as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut " +
          "pub ref return self Self static struct super trait type unsafe use where while",
      ),
      constants = setOf("true", "false", "None", "Some", "Ok", "Err"),
    )
  private val swift =
    Language(
      words(
        "actor associatedtype async await break case catch class continue default defer deinit do else enum extension " +
          "fallthrough fileprivate for func guard if import in init inout internal is let open operator private " +
          "protocol public repeat rethrows return self Self static struct subscript super switch throw throws try var where while",
      ),
      constants = setOf("true", "false", "nil"),
      tripleQuotes = true,
    )
  private val c = Language(words(C_FAMILY + " #include #define #ifdef #ifndef #endif #pragma"), constants = setOf("true", "false", "NULL", "nullptr"))
  private val cpp =
    Language(
      words(
        "$C_FAMILY bool catch class constexpr delete explicit friend mutable namespace new noexcept operator private " +
          "protected public template this throw try typename using virtual override final #include #define #pragma",
      ),
      constants = setOf("true", "false", "NULL", "nullptr"),
    )
  private val csharp =
    Language(
      words(
        "abstract as async await base bool break byte case catch char class const continue decimal default delegate do " +
          "double else enum event explicit extern finally fixed float for foreach get if implicit in int interface " +
          "internal is lock long namespace new object operator out override params private protected public readonly " +
          "record ref return sealed set short static string struct switch this throw try typeof uint ulong using var " +
          "virtual void volatile while yield",
      ),
    )
  private val ruby =
    Language(
      words(
        "alias and begin break case class def defined? do else elsif end ensure for if in module next not or redo " +
          "rescue retry return self super then undef unless until when while yield require attr_accessor",
      ),
      constants = setOf("true", "false", "nil"),
      lineComments = listOf("#"),
      blockComment = null,
    )
  private val php =
    Language(
      words(
        "abstract and as break case catch class clone const continue declare default do echo else elseif empty extends " +
          "final finally fn for foreach function global if implements include instanceof interface isset list match " +
          "namespace new or print private protected public readonly require return static switch throw trait try use var while yield",
      ),
      lineComments = listOf("//", "#"),
      variables = true,
    )
  private val shell =
    Language(
      words(
        "if then else elif fi case esac for while until do done in function return exit local export readonly unset " +
          "source alias set shift break continue echo cd",
      ),
      constants = emptySet(),
      lineComments = listOf("#"),
      blockComment = null,
      capitalizedTypes = false,
      variables = true,
    )
  private val sql =
    Language(
      words(
        "select from where insert into values update set delete create table index view drop alter add column primary " +
          "key foreign references join left right inner outer full cross on group by order having limit offset as and or " +
          "not null is in exists between like distinct union all case when then else end with returning default unique " +
          "begin commit rollback transaction pragma integer text real blob",
      ),
      constants = setOf("true", "false", "null"),
      lineComments = listOf("--"),
      capitalizedTypes = false,
    )
  private val json = Language(emptySet(), lineComments = listOf("//"), quotes = "\"", capitalizedTypes = false)
  private val yaml =
    Language(emptySet(), constants = setOf("true", "false", "null", "yes", "no", "on", "off"), lineComments = listOf("#"), blockComment = null, capitalizedTypes = false)
  private val toml = Language(emptySet(), lineComments = listOf("#"), blockComment = null, capitalizedTypes = false)
  private val css =
    Language(words("@media @import @keyframes @font-face !important"), constants = emptySet(), lineComments = emptyList(), capitalizedTypes = false)
  private val markup = Language(emptySet(), constants = emptySet(), lineComments = emptyList(), blockComment = "<!--" to "-->", capitalizedTypes = false)

  private val languages: Map<String, Language> =
    buildMap {
      listOf("kotlin", "kt", "kts").forEach { put(it, kotlin) }
      put("java", java)
      put("scala", java)
      put("groovy", java)
      put("gradle", kotlin)
      listOf("javascript", "js", "jsx", "mjs", "cjs", "typescript", "ts", "tsx", "mts", "cts").forEach { put(it, javascript) }
      listOf("python", "py", "python3").forEach { put(it, python) }
      listOf("go", "golang").forEach { put(it, go) }
      listOf("rust", "rs").forEach { put(it, rust) }
      put("swift", swift)
      listOf("c", "h", "objc", "objective-c").forEach { put(it, c) }
      listOf("cpp", "c++", "cc", "cxx", "hpp", "hh").forEach { put(it, cpp) }
      listOf("csharp", "cs", "c#").forEach { put(it, csharp) }
      listOf("ruby", "rb").forEach { put(it, ruby) }
      put("php", php)
      listOf("bash", "sh", "shell", "zsh", "console", "shellscript", "fish", "powershell", "ps1").forEach { put(it, shell) }
      listOf("sql", "sqlite", "postgres", "postgresql", "mysql").forEach { put(it, sql) }
      listOf("json", "jsonc", "json5").forEach { put(it, json) }
      listOf("yaml", "yml").forEach { put(it, yaml) }
      put("toml", toml)
      put("ini", toml)
      listOf("css", "scss", "less").forEach { put(it, css) }
      listOf("html", "xml", "svg", "vue", "svelte").forEach { put(it, markup) }
    }

  fun supports(language: String?): Boolean = language != null && (language.lowercase() in languages || language.lowercase() in setOf("diff", "patch"))

  fun highlight(language: String?, code: String): List<CodeSpan> {
    if (language == null || code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) return emptyList()
    val key = language.lowercase()
    if (key == "diff" || key == "patch") return highlightDiff(code)
    val spec = languages[key] ?: return emptyList()
    return if (spec === markup) highlightMarkup(code) else Lexer(code, spec).run()
  }

  private fun highlightDiff(code: String): List<CodeSpan> {
    val spans = ArrayList<CodeSpan>()
    var start = 0
    while (start < code.length) {
      val newline = code.indexOf('\n', start).let { if (it < 0) code.length else it }
      if (newline > start) {
        val token =
          when {
            code.startsWith("+++", start) || code.startsWith("---", start) -> CodeToken.Type
            code[start] == '+' -> CodeToken.String
            code[start] == '-' -> CodeToken.Keyword
            code.startsWith("@@", start) -> CodeToken.Function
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
    while (index < code.length) {
      when {
        code.startsWith("<!--", index) -> {
          val end = code.indexOf("-->", index + 4).let { if (it < 0) code.length else it + 3 }
          spans.add(CodeSpan(index, end, CodeToken.Comment))
          index = end
        }
        code[index] == '<' -> {
          var nameStart = index + 1
          if (nameStart < code.length && (code[nameStart] == '/' || code[nameStart] == '!' || code[nameStart] == '?')) nameStart++
          var nameEnd = nameStart
          while (nameEnd < code.length && (code[nameEnd].isLetterOrDigit() || code[nameEnd] in "-_:.")) nameEnd++
          if (nameEnd > nameStart) spans.add(CodeSpan(nameStart, nameEnd, CodeToken.Keyword))
          index = nameEnd
          while (index < code.length && code[index] != '>') {
            val char = code[index]
            if (char == '"' || char == '\'') {
              val close = code.indexOf(char, index + 1).let { if (it < 0) code.length - 1 else it }
              spans.add(CodeSpan(index, close + 1, CodeToken.String))
              index = close + 1
            } else if (char.isLetter()) {
              val start = index
              while (index < code.length && (code[index].isLetterOrDigit() || code[index] in "-_:")) index++
              spans.add(CodeSpan(start, index, CodeToken.Constant))
            } else {
              index++
            }
          }
          index++
        }
        else -> index++
      }
    }
    return spans
  }

  private class Lexer(private val code: String, private val spec: Language) {
    private val spans = ArrayList<CodeSpan>()

    fun run(): List<CodeSpan> {
      var index = 0
      val length = code.length
      while (index < length) {
        val char = code[index]
        val comment = spec.lineComments.firstOrNull { code.startsWith(it, index) }
        if (comment != null && (comment != "#" || index == 0 || !code[index - 1].isLetterOrDigit())) {
          val end = code.indexOf('\n', index).let { if (it < 0) length else it }
          add(index, end, CodeToken.Comment)
          index = end
          continue
        }
        val block = spec.blockComment
        if (block != null && code.startsWith(block.first, index)) {
          val end = code.indexOf(block.second, index + block.first.length).let { if (it < 0) length else it + block.second.length }
          add(index, end, CodeToken.Comment)
          index = end
          continue
        }
        if (char in spec.quotes) {
          index = string(index, char)
          continue
        }
        if (char.isDigit() || (char == '.' && index + 1 < length && code[index + 1].isDigit())) {
          if (index == 0 || !isIdentifierPart(code[index - 1])) {
            val end = number(index)
            add(index, end, CodeToken.Number)
            index = end
            continue
          }
        }
        if (spec.variables && char == '$' && index + 1 < length && (isIdentifierStart(code[index + 1]) || code[index + 1] == '{')) {
          var end = index + 1
          if (code[end] == '{') {
            end = code.indexOf('}', end).let { if (it < 0) length else it + 1 }
          } else {
            while (end < length && isIdentifierPart(code[end])) end++
          }
          add(index, end, CodeToken.Constant)
          index = end
          continue
        }
        if (isIdentifierStart(char) || ((char == '@' || char == '#') && index + 1 < length && isIdentifierStart(code[index + 1]))) {
          var end = index + 1
          while (end < length && (isIdentifierPart(code[end]) || (code[end] == '?' && spec === ruby))) end++
          val word = code.substring(index, end)
          val token =
            when {
              word in spec.keywords || (spec === sql && word.lowercase() in spec.keywords) -> CodeToken.Keyword
              word in spec.constants -> CodeToken.Constant
              char == '@' -> CodeToken.Type
              nextNonSpace(end) == '(' -> CodeToken.Function
              spec.capitalizedTypes && char.isUpperCase() && word.any { it.isLowerCase() } -> CodeToken.Type
              else -> null
            }
          if (token != null) add(index, end, token)
          index = end
          continue
        }
        index++
      }
      return spans
    }

    private fun string(start: Int, quote: Char): Int {
      val length = code.length
      if (spec.tripleQuotes && code.startsWith("$quote$quote$quote", start)) {
        val end = code.indexOf("$quote$quote$quote", start + 3).let { if (it < 0) length else it + 3 }
        add(start, end, CodeToken.String)
        return end
      }
      var index = start + 1
      while (index < length) {
        val char = code[index]
        if (char == '\\') {
          index += 2
          continue
        }
        if (char == quote) {
          index++
          break
        }
        if (char == '\n' && quote != '`') break
        index++
      }
      val end = minOf(index, length)
      add(start, end, CodeToken.String)
      return end
    }

    private fun number(start: Int): Int {
      var index = start
      val length = code.length
      if (code.startsWith("0x", index) || code.startsWith("0X", index) || code.startsWith("0b", index)) index += 2
      while (index < length && (code[index].isLetterOrDigit() || code[index] == '_' || code[index] == '.')) {
        if (code[index] == '.' && (index + 1 >= length || !code[index + 1].isDigit())) break
        index++
      }
      return index
    }

    private fun nextNonSpace(from: Int): Char? {
      var index = from
      while (index < code.length && code[index] == ' ') index++
      return code.getOrNull(index)
    }

    private fun add(start: Int, end: Int, token: CodeToken) {
      if (end > start) spans.add(CodeSpan(start, end, token))
    }

    private fun isIdentifierStart(char: Char) = char.isLetter() || char == '_' || char == '$' && !spec.variables

    private fun isIdentifierPart(char: Char) = char.isLetterOrDigit() || char == '_' || char == '$' && !spec.variables
  }
}
