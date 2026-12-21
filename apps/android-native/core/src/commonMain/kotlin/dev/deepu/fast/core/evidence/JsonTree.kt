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
        else -> readRaw().let { if (it == "true" || it == "false" || NUMBER.matches(it)) Literal(it) else fail("not a value") }
      }
    }

    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
  }
}

internal fun JsonTree.isBlankValue(): Boolean =
  when (this) {
    is JsonTree.Str -> value.isBlank()
    is JsonTree.Literal -> text == "null"
    is JsonTree.Arr -> items.isEmpty()
    is JsonTree.Obj -> members.isEmpty()
  }

/** The value written the way `JSON.stringify(value, null, 2)` writes it. */
internal fun JsonTree.pretty(): String = StringBuilder().also { write(it, 0) }.toString()

private fun JsonTree.write(out: StringBuilder, indent: Int) {
  when (this) {
    is JsonTree.Str -> JsonWriter.quote(out, value)
    is JsonTree.Literal -> out.append(text)
    is JsonTree.Arr -> {
      if (items.isEmpty()) {
        out.append("[]")
        return
      }
      out.append("[\n")
      items.forEachIndexed { index, item ->
        out.pad(indent + 2)
        item.write(out, indent + 2)
        if (index < items.size - 1) out.append(',')
        out.append('\n')
      }
      out.pad(indent).append(']')
    }
    is JsonTree.Obj -> {
      if (members.isEmpty()) {
        out.append("{}")
        return
      }
      out.append("{\n")
      members.forEachIndexed { index, (key, value) ->
        out.pad(indent + 2)
        JsonWriter.quote(out, key)
        out.append(": ")
        value.write(out, indent + 2)
        if (index < members.size - 1) out.append(',')
        out.append('\n')
      }
      out.pad(indent).append('}')
    }
  }
}

private fun StringBuilder.pad(spaces: Int): StringBuilder {
  repeat(spaces) { append(' ') }
  return this
}
