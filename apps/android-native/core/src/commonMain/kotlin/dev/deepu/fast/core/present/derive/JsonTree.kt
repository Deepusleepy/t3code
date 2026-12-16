package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.RawJson

internal sealed interface JsonTree {
  class Obj(val members: Map<String, JsonTree>) : JsonTree {
    operator fun get(key: String): JsonTree? = members[key]

    fun string(key: String): String? = (members[key] as? Str)?.value

    fun obj(key: String): Obj? = members[key] as? Obj
  }

  class Arr(val items: List<JsonTree>) : JsonTree

  class Str(val value: String) : JsonTree

  class Num(val text: String) : JsonTree

  class Bool(val value: Boolean) : JsonTree

  data object Null : JsonTree

  companion object {
    fun parse(raw: RawJson?): JsonTree? {
      val text = raw?.text ?: return null
      return try {
        val parser = Parser(text)
        val value = parser.value(0)
        if (parser.atEnd()) value else null
      } catch (_: IllegalArgumentException) {
        null
      } catch (_: IndexOutOfBoundsException) {
        null
      }
    }
  }

  private class Parser(private val text: String) {
    private var pos = 0

    fun atEnd(): Boolean {
      skip()
      return pos == text.length
    }

    fun value(depth: Int): JsonTree {
      require(depth <= MAX_DEPTH)
      skip()
      return when (val c = text[pos]) {
        '{' -> obj(depth)
        '[' -> arr(depth)
        '"' -> Str(string())
        't' -> literal("true", Bool(true))
        'f' -> literal("false", Bool(false))
        'n' -> literal("null", Null)
        else -> {
          require(c == '-' || c in '0'..'9')
          val start = pos
          while (pos < text.length && (text[pos] in '0'..'9' || text[pos] in "+-.eE")) pos++
          Num(text.substring(start, pos))
        }
      }
    }

    private fun obj(depth: Int): Obj {
      pos++
      val members = LinkedHashMap<String, JsonTree>()
      skip()
      if (text[pos] == '}') {
        pos++
        return Obj(members)
      }
      while (true) {
        skip()
        require(text[pos] == '"')
        val key = string()
        skip()
        require(text[pos++] == ':')
        members[key] = value(depth + 1)
        skip()
        when (text[pos++]) {
          ',' -> continue
          '}' -> return Obj(members)
          else -> throw IllegalArgumentException("object")
        }
      }
    }

    private fun arr(depth: Int): Arr {
      pos++
      val items = ArrayList<JsonTree>()
      skip()
      if (text[pos] == ']') {
        pos++
        return Arr(items)
      }
      while (true) {
        items.add(value(depth + 1))
        skip()
        when (text[pos++]) {
          ',' -> continue
          ']' -> return Arr(items)
          else -> throw IllegalArgumentException("array")
        }
      }
    }

    private fun string(): String {
      val start = ++pos
      while (true) {
        when (text[pos]) {
          '"' -> return text.substring(start, pos++)
          '\\' -> break
          else -> pos++
        }
      }
      val out = StringBuilder(pos - start + 16).append(text, start, pos)
      while (true) {
        val c = text[pos++]
        when (c) {
          '"' -> return out.toString()
          '\\' ->
            when (val e = text[pos++]) {
              'n' -> out.append('\n')
              't' -> out.append('\t')
              'r' -> out.append('\r')
              'b' -> out.append('\b')
              'f' -> out.append('\u000C')
              'u' -> {
                out.append(text.substring(pos, pos + 4).toInt(16).toChar())
                pos += 4
              }
              else -> out.append(e)
            }
          else -> out.append(c)
        }
      }
    }

    private fun literal(word: String, value: JsonTree): JsonTree {
      require(text.startsWith(word, pos))
      pos += word.length
      return value
    }

    private fun skip() {
      while (pos < text.length && text[pos].isWhitespace()) pos++
    }
  }
}

private const val MAX_DEPTH = 64
