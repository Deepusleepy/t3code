package dev.deepu.fast.core.wire

object JsonWriter {
  fun quote(out: StringBuilder, value: String) {
    out.append('"')
    for (i in 0 until value.length) {
      when (val c = value[i]) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\b' -> out.append("\\b")
        '\u000C' -> out.append("\\f")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else ->
          if (c.code < 0x20) {
            out.append("\\u00")
            out.append(HEX[(c.code ushr 4) and 0xF])
            out.append(HEX[c.code and 0xF])
          } else {
            out.append(c)
          }
      }
    }
    out.append('"')
  }

  fun quote(value: String): String = buildString(value.length + 2) { quote(this, value) }

  fun encodeStringMap(map: Map<String, String>): String =
    buildString(map.size * 32 + 2) {
      append('{')
      var first = true
      for ((k, v) in map) {
        if (!first) append(',')
        first = false
        quote(this, k)
        append(':')
        quote(this, v)
      }
      append('}')
    }

  fun decodeStringMap(text: String): Map<String, String> {
    val r = JsonReader(text)
    val out = LinkedHashMap<String, String>()
    r.beginObject()
    while (true) {
      val key = r.nextKeyString() ?: break
      out[key] = r.readString()
    }
    r.expectEnd()
    return out
  }

  private const val HEX = "0123456789abcdef"
}
