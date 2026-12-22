package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.WireFault

/** A JSON value kept as written: members in order and repeated keys intact, numbers as their source text. */
internal sealed interface JsonTree {
  class Str(val value: String) : JsonTree

  /** A number, `true`, `false` or `null`, as written. */
  class Literal(val text: String) : JsonTree

  class Arr(val items: List<JsonTree>) : JsonTree

  class Obj(val members: List<Pair<String, JsonTree>>) : JsonTree {
    operator fun get(key: String): JsonTree? = members.firstOrNull { it.first == key }?.second

    fun string(key: String): String? = (get(key) as? Str)?.value
  }

  companion object {
    val Null = Literal("null")

    /** [text] as one JSON value, or null when it is not exactly one. */
    fun parse(text: String, start: Int = 0, end: Int = text.length): JsonTree? =
      try {
        val reader = JsonReader(text, start, end)
        reader.readTree(0).also { reader.expectEnd() }
      } catch (_: WireFault) {
        null
      } catch (_: IndexOutOfBoundsException) {
        null
      } catch (_: NumberFormatException) {
        null
      }

    private const val MAX_DEPTH = 256

    private fun JsonReader.readTree(depth: Int): JsonTree {
      if (depth > MAX_DEPTH) fail("too deep")
      return when {
        isObject() -> {
          beginObject()
          val members = ArrayList<Pair<String, JsonTree>>()
          while (true) {
            val key = nextKeyString() ?: break
            members += key to readTree(depth + 1)
          }
          Obj(members)
        }
        isArray() -> {
          beginArray()
          val items = ArrayList<JsonTree>()
          while (nextElement()) items += readTree(depth + 1)
          Arr(items)
        }
        isString() -> Str(readString())
        readNull() -> Null
        else -> readRaw().let { if (it == "true" || it == "false" || isNumber(it)) Literal(it) else fail("not a value") }
      }
    }

    private fun isNumber(text: String): Boolean {
      var at = if (text.startsWith('-')) 1 else 0
      fun digits(): Boolean {
        val from = at
        while (at < text.length && text[at] in '0'..'9') at++
        return at > from
      }
      val whole = at
      if (!digits() || (text[whole] == '0' && at > whole + 1)) return false
      if (at < text.length && text[at] == '.') {
        at++
        if (!digits()) return false
      }
      if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
        at++
        if (at < text.length && (text[at] == '+' || text[at] == '-')) at++
        if (!digits()) return false
      }
      return at == text.length
    }
  }
}

internal fun JsonTree.isBlankValue(): Boolean =
  when (this) {
    is JsonTree.Str -> value.isBlank()
    is JsonTree.Literal -> text == "null"
    is JsonTree.Arr -> items.isEmpty()
    is JsonTree.Obj -> members.isEmpty()
  }

/** The value written the way `JSON.stringify(value, null, 2)` writes it, or null when that takes more than [limit] characters. */
internal fun JsonTree.pretty(limit: Int): String? {
  val out = StringBuilder()
  return if (write(out, 0, limit)) out.toString() else null
}

private fun JsonTree.write(out: StringBuilder, indent: Int, limit: Int): Boolean {
  when (this) {
    is JsonTree.Str -> JsonWriter.quote(out, value)
    is JsonTree.Literal -> out.append(text)
    is JsonTree.Arr -> {
      if (items.isEmpty()) {
        out.append("[]")
      } else {
        out.append("[\n")
        items.forEachIndexed { index, item ->
          out.pad(indent + 2)
          if (!item.write(out, indent + 2, limit)) return false
          if (index < items.size - 1) out.append(',')
          out.append('\n')
        }
        out.pad(indent).append(']')
      }
    }
    is JsonTree.Obj -> {
      if (members.isEmpty()) {
        out.append("{}")
      } else {
        out.append("{\n")
        members.forEachIndexed { index, (key, value) ->
          out.pad(indent + 2)
          JsonWriter.quote(out, key)
          out.append(": ")
          if (!value.write(out, indent + 2, limit)) return false
          if (index < members.size - 1) out.append(',')
          out.append('\n')
        }
        out.pad(indent).append('}')
      }
    }
  }
  return out.length <= limit
}

private fun StringBuilder.pad(spaces: Int): StringBuilder {
  repeat(spaces) { append(' ') }
  return this
}
