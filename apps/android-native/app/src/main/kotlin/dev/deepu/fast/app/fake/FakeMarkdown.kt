package dev.deepu.fast.app.fake

import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.CodeToken
import dev.deepu.fast.core.model.InlineSpan
import dev.deepu.fast.core.model.InlineStyle
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdListItem
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable

object FakeMarkdown {
  fun parse(source: String): List<MdBlock> {
    val lines = source.split('\n')
    val blocks = ArrayList<MdBlock>()
    var i = 0
    while (i < lines.size) {
      val line = lines[i]
      when {
        line.isBlank() -> i++
        line.startsWith("```") -> {
          val language = line.removePrefix("```").trim().ifEmpty { null }
          val body = StringBuilder()
          i++
          while (i < lines.size && !lines[i].startsWith("```")) {
            if (body.isNotEmpty()) body.append('\n')
            body.append(lines[i])
            i++
          }
          i++
          val code = body.toString()
          blocks += MdCode(language, code, highlight(code))
        }
        line.startsWith("#") -> {
          val level = line.takeWhile { it == '#' }.length
          blocks += MdHeading(level, inline(line.drop(level).trim()))
          i++
        }
        line.trim() == "---" -> {
          blocks += MdRule
          i++
        }
        line.startsWith("> ") -> {
          val quoted = StringBuilder()
          while (i < lines.size && lines[i].startsWith("> ")) {
            quoted.append(lines[i].removePrefix("> ")).append('\n')
            i++
          }
          blocks += MdQuote(parse(quoted.toString()))
        }
        line.startsWith("|") -> {
          val rows = ArrayList<List<MdInline>>()
          while (i < lines.size && lines[i].startsWith("|")) {
            val cells = lines[i].trim().trim('|').split('|').map { it.trim() }
            if (cells.none { it.isNotEmpty() && it.any { ch -> ch != '-' && ch != ':' } }) {
              i++
              continue
            }
            rows += cells.map { inline(it) }
            i++
          }
          if (rows.isNotEmpty()) blocks += MdTable(rows.first(), rows.drop(1))
        }
        isBullet(line) || isOrdered(line) -> {
          val ordered = isOrdered(line)
          val items = ArrayList<MdListItem>()
          while (i < lines.size && (if (ordered) isOrdered(lines[i]) else isBullet(lines[i]))) {
            val raw = lines[i]
            var text = if (ordered) raw.substringAfter(". ") else raw.drop(2)
            var checked: Boolean? = null
            if (text.startsWith("[ ] ")) {
              checked = false
              text = text.drop(4)
            } else if (text.startsWith("[x] ")) {
              checked = true
              text = text.drop(4)
            }
            items += MdListItem(checked, listOf(MdParagraph(inline(text))))
            i++
          }
          blocks += MdList(ordered, 1, items)
        }
        else -> {
          val paragraph = StringBuilder()
          while (
            i < lines.size &&
              lines[i].isNotBlank() &&
              !lines[i].startsWith("```") &&
              !lines[i].startsWith("#") &&
              !lines[i].startsWith("> ") &&
              !isBullet(lines[i]) &&
              !isOrdered(lines[i]) &&
              !lines[i].startsWith("|")
          ) {
            if (paragraph.isNotEmpty()) paragraph.append(' ')
            paragraph.append(lines[i].trim())
            i++
          }
          blocks += MdParagraph(inline(paragraph.toString()))
        }
      }
    }
    return blocks
  }

  private fun isBullet(line: String) = line.startsWith("- ") || line.startsWith("* ")

  private fun isOrdered(line: String): Boolean {
    val dot = line.indexOf(". ")
    return dot in 1..3 && line.substring(0, dot).all { it.isDigit() }
  }

  fun inline(source: String): MdInline {
    val out = StringBuilder()
    val spans = ArrayList<InlineSpan>()
    var i = 0
    while (i < source.length) {
      val c = source[i]
      when {
        source.startsWith("**", i) -> {
          val end = source.indexOf("**", i + 2)
          if (end < 0) {
            out.append(source, i, source.length)
            i = source.length
          } else {
            val start = out.length
            out.append(source, i + 2, end)
            spans += InlineSpan(start, out.length, InlineStyle.Bold)
            i = end + 2
          }
        }
        c == '`' -> {
          val end = source.indexOf('`', i + 1)
          if (end < 0) {
            out.append(source, i, source.length)
            i = source.length
          } else {
            val start = out.length
            out.append(source, i + 1, end)
            spans += InlineSpan(start, out.length, InlineStyle.Code)
            i = end + 1
          }
        }
        c == '[' -> {
          val close = source.indexOf("](", i)
          val end = if (close < 0) -1 else source.indexOf(')', close)
          if (close < 0 || end < 0) {
            out.append(c)
            i++
          } else {
            val start = out.length
            out.append(source, i + 1, close)
            spans += InlineSpan(start, out.length, InlineStyle.Link, source.substring(close + 2, end))
            i = end + 1
          }
        }
        c == '_' && i + 1 < source.length && source[i + 1] != ' ' -> {
          val end = source.indexOf('_', i + 1)
          if (end < 0) {
            out.append(c)
            i++
          } else {
            val start = out.length
            out.append(source, i + 1, end)
            spans += InlineSpan(start, out.length, InlineStyle.Italic)
            i = end + 1
          }
        }
        else -> {
          out.append(c)
          i++
        }
      }
    }
    return MdInline(out.toString(), spans)
  }

  private val keywords =
    setOf(
      "fun", "val", "var", "class", "object", "interface", "return", "if", "else", "when", "for", "while",
      "import", "package", "private", "override", "suspend", "const", "let", "function", "export", "async",
      "await", "type", "new", "true", "false", "null",
    )

  fun highlight(code: String): List<CodeSpan> {
    val spans = ArrayList<CodeSpan>()
    var i = 0
    while (i < code.length) {
      val c = code[i]
      when {
        c == '/' && i + 1 < code.length && code[i + 1] == '/' -> {
          val end = code.indexOf('\n', i).let { if (it < 0) code.length else it }
          spans += CodeSpan(i, end, CodeToken.Comment)
          i = end
        }
        c == '"' || c == '\'' -> {
          var end = i + 1
          while (end < code.length && code[end] != c && code[end] != '\n') end++
          end = (end + 1).coerceAtMost(code.length)
          spans += CodeSpan(i, end, CodeToken.String)
          i = end
        }
        c.isDigit() -> {
          var end = i
          while (end < code.length && (code[end].isDigit() || code[end] == '.')) end++
          spans += CodeSpan(i, end, CodeToken.Number)
          i = end
        }
        c.isLetter() || c == '_' -> {
          var end = i
          while (end < code.length && (code[end].isLetterOrDigit() || code[end] == '_')) end++
          val word = code.substring(i, end)
          when {
            word in keywords -> spans += CodeSpan(i, end, CodeToken.Keyword)
            word[0].isUpperCase() -> spans += CodeSpan(i, end, CodeToken.Type)
            end < code.length && code[end] == '(' -> spans += CodeSpan(i, end, CodeToken.Function)
          }
          i = end
        }
        else -> i++
      }
    }
    return spans
  }
}
