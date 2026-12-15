package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.Timestamp
import kotlin.concurrent.Volatile

/** A value the wire contract does not allow. [form] names the opt-in whose encoding was being read, when one was. */
class WireFault(message: String, val form: OptIn? = null) : RuntimeException(message)

/**
 * The names one decoder matches without allocating. [read] and [skipped] together are the decoder's
 * whole view of a record, which the drift test compares against the upstream contract.
 */
abstract class KeyTable {
  private val names = ArrayList<String>()
  private val ignored = ArrayList<String>()

  @Volatile private var index: Index? = null

  val read: List<String>
    get() = names

  val skipped: List<String>
    get() = ignored

  protected fun key(name: String): Int {
    names.add(name)
    return names.size - 1
  }

  protected fun skip(vararg skipped: String) {
    ignored.addAll(skipped)
  }

  fun nameOf(key: Int): String = names[key]

  internal fun find(text: String, start: Int, end: Int, hash: Int): Int {
    val built = index ?: Index(names).also { index = it }
    var slot = hash and built.mask
    while (true) {
      val candidate = built.slots[slot]
      if (candidate == EMPTY) return JsonReader.UNKNOWN
      val name = names[candidate]
      if (name.length == end - start && text.regionMatches(start, name, 0, name.length)) return candidate
      slot = (slot + 1) and built.mask
    }
  }

  private class Index(names: List<String>) {
    val mask: Int
    val slots: IntArray

    init {
      var capacity = 4
      while (capacity < names.size * 2) capacity = capacity shl 1
      mask = capacity - 1
      slots = IntArray(capacity) { EMPTY }
      for (position in names.indices) {
        var slot = hashOf(names[position]) and mask
        while (slots[slot] != EMPTY) slot = (slot + 1) and mask
        slots[slot] = position
      }
    }
  }

  private companion object {
    const val EMPTY = -1

    fun hashOf(name: String): Int {
      var hash = 0
      for (char in name) hash = hash * 31 + char.code
      return hash
    }
  }
}

/** A bounded cache of recently read strings, so an id repeated across records is one object. */
class StringPool(capacity: Int = 256) {
  private val entries = arrayOfNulls<String>(capacity)
  private val mask = capacity - 1

  init {
    require(capacity > 0 && capacity and mask == 0) { "capacity must be a power of two" }
  }

  fun take(text: String, start: Int, end: Int, hash: Int): String {
    val slot = (hash xor (hash ushr 16)) and mask
    val held = entries[slot]
    if (held != null && held.length == end - start && text.regionMatches(start, held, 0, held.length)) return held
    return text.substring(start, end).also { entries[slot] = it }
  }
}

/**
 * A pull reader over one JSON text. It never builds a tree: callers read the fields they keep and
 * skip the rest, and skipping allocates nothing.
 */
class JsonReader(text: String = "", start: Int = 0, end: Int = text.length) {
  var text: String = text
    private set

  var pos: Int = start

  var limit: Int = end
    private set

  fun reset(text: String, start: Int = 0, end: Int = text.length) {
    this.text = text
    pos = start
    limit = end
  }

  fun fail(message: String): Nothing = throw WireFault("$message at $pos")

  private fun skipWhitespace(): Int {
    while (pos < limit) {
      val char = text[pos]
      if (char != ' ' && char != '\n' && char != '\r' && char != '\t') return char.code
      pos++
    }
    return END_OF_TEXT
  }

  fun beginObject() {
    if (skipWhitespace() != '{'.code) fail("expected object")
    pos++
  }

  /** The next member's key in [keys], [UNKNOWN] for any other key, or [END] once the object closes. */
  fun nextKey(keys: KeyTable): Int {
    var char = skipWhitespace()
    if (char == ','.code) {
      pos++
      char = skipWhitespace()
    }
    if (char == '}'.code) {
      pos++
      return END
    }
    if (char != '"'.code) fail("expected key")
    val start = ++pos
    var hash = 0
    var escaped = false
    while (true) {
      if (pos >= limit) fail("unterminated key")
      val current = text[pos]
      if (current == '"') break
      if (current == '\\') {
        escaped = true
        pos++
      }
      hash = hash * 31 + current.code
      pos++
    }
    val end = pos++
    if (skipWhitespace() != ':'.code) fail("expected colon")
    pos++
    return if (escaped) UNKNOWN else keys.find(text, start, end, hash)
  }

  fun beginArray() {
    if (skipWhitespace() != '['.code) fail("expected array")
    pos++
  }

  fun nextElement(): Boolean {
    var char = skipWhitespace()
    if (char == ','.code) {
      pos++
      char = skipWhitespace()
    }
    if (char == ']'.code) {
      pos++
      return false
    }
    if (char == END_OF_TEXT) fail("unterminated array")
    return true
  }

  fun peek(): Int = skipWhitespace()

  fun isString(): Boolean = skipWhitespace() == '"'.code

  fun isNumber(): Boolean {
    val char = skipWhitespace()
    return char == '-'.code || (char >= '0'.code && char <= '9'.code)
  }

  fun isObject(): Boolean = skipWhitespace() == '{'.code

  fun isArray(): Boolean = skipWhitespace() == '['.code

  /** Consumes a `null` and answers true, or leaves any other value in place. */
  fun readNull(): Boolean {
    if (skipWhitespace() != 'n'.code) return false
    literal("null")
    return true
  }

  private fun literal(word: String) {
    if (!text.regionMatches(pos, word, 0, word.length) || pos + word.length > limit) fail("expected $word")
    pos += word.length
  }

  fun readBoolean(): Boolean =
    when (skipWhitespace()) {
      't'.code -> true.also { literal("true") }
      'f'.code -> false.also { literal("false") }
      else -> fail("expected boolean")
    }

  fun readLong(): Long {
    skipWhitespace()
    val start = pos
    var index = start
    val negative = index < limit && text[index] == '-'
    if (negative) index++
    val digits = index
    var value = 0L
    while (index < limit) {
      val digit = text[index] - '0'
      if (digit < 0 || digit > 9) break
      value = value * 10 + digit
      index++
    }
    if (index == digits) fail("expected number")
    if (index < limit && (text[index] == '.' || text[index] == 'e' || text[index] == 'E')) {
      while (index < limit && text[index].isNumberTail()) index++
      pos = index
      return text.substring(start, index).toDoubleOrNull()?.toLong() ?: fail("malformed number")
    }
    pos = index
    return if (negative) -value else value
  }

  private fun Char.isNumberTail() = this in '0'..'9' || this == '.' || this == 'e' || this == 'E' || this == '+' || this == '-'

  fun readInt(): Int = readLong().toInt()

  fun readString(): String {
    if (skipWhitespace() != '"'.code) fail("expected string")
    val start = pos + 1
    var index = start
    while (true) {
      if (index >= limit) fail("unterminated string")
      val char = text[index]
      if (char == '"') {
        pos = index + 1
        return text.substring(start, index)
      }
      if (char == '\\') return readEscaped(start, index)
      index++
    }
  }

  fun readStringOrNull(): String? = if (readNull()) null else readString()

  /** Reads a string through [pool], so repeated values share one object. */
  fun readPooled(pool: StringPool): String {
    if (skipWhitespace() != '"'.code) fail("expected string")
    val start = pos + 1
    var index = start
    var hash = 0
    while (true) {
      if (index >= limit) fail("unterminated string")
      val char = text[index]
      if (char == '"') {
        pos = index + 1
        return pool.take(text, start, index, hash)
      }
      if (char == '\\') return readEscaped(start, index)
      hash = hash * 31 + char.code
      index++
    }
  }

  private fun readEscaped(start: Int, firstEscape: Int): String {
    val out = StringBuilder(firstEscape - start + 16)
    out.append(text, start, firstEscape)
    var index = firstEscape
    while (true) {
      if (index >= limit) fail("unterminated string")
      val char = text[index++]
      if (char == '"') {
        pos = index
        return out.toString()
      }
      if (char != '\\') {
        out.append(char)
        continue
      }
      if (index >= limit) fail("unterminated escape")
      when (val escape = text[index++]) {
        '"', '\\', '/' -> out.append(escape)
        'n' -> out.append('\n')
        't' -> out.append('\t')
        'r' -> out.append('\r')
        'b' -> out.append('\b')
        'f' -> out.append('\u000C')
        'u' -> {
          if (index + 4 > limit) fail("unterminated unicode escape")
          var code = 0
          repeat(4) {
            val digit = text[index++].digitToIntOrNull(16) ?: fail("malformed unicode escape")
            code = code * 16 + digit
          }
          out.append(code.toChar())
        }
        else -> fail("unknown escape")
      }
    }
  }

  /** The index in [tokens] of the next string, or [UNKNOWN]. Consumes the string either way. */
  fun readToken(tokens: KeyTable): Int {
    if (skipWhitespace() != '"'.code) fail("expected string")
    val start = pos + 1
    var index = start
    var hash = 0
    while (true) {
      if (index >= limit) fail("unterminated string")
      val char = text[index]
      if (char == '"') break
      if (char == '\\') {
        skipString()
        return UNKNOWN
      }
      hash = hash * 31 + char.code
      index++
    }
    pos = index + 1
    return tokens.find(text, start, index, hash)
  }

  /** ISO-8601 to epoch milliseconds straight from the text. `null` is [Timestamp.None]. */
  fun readTimestamp(): Timestamp {
    if (readNull()) return Timestamp.None
    if (skipWhitespace() != '"'.code) fail("expected timestamp")
    val start = pos + 1
    skipString()
    return Timestamp(IsoTime.parse(text, start, pos - 1))
  }

  fun skipValue() {
    when (skipWhitespace()) {
      '"'.code -> skipString()
      '{'.code, '['.code -> skipContainer()
      END_OF_TEXT -> fail("expected value")
      else -> skipScalar()
    }
  }

  /** The raw JSON of the next value, for payloads the model keeps opaque. */
  fun readRaw(): String {
    skipWhitespace()
    val start = pos
    skipValue()
    return text.substring(start, pos)
  }

  private fun skipScalar() {
    while (pos < limit) {
      val char = text[pos]
      if (char == ',' || char == '}' || char == ']' || char == ' ' || char == '\n' || char == '\r' || char == '\t') return
      pos++
    }
  }

  private fun skipString() {
    pos = stringEnd(text, pos, limit)
  }

  /** The index just past the string that opens at [open]. */
  private fun stringEnd(text: String, open: Int, limit: Int): Int {
    var from = open + 1
    while (true) {
      val quote = text.indexOf('"', from)
      if (quote < 0 || quote >= limit) {
        pos = open
        fail("unterminated string")
      }
      var back = quote - 1
      while (back > open && text[back] == '\\') back--
      if ((quote - back) and 1 == 1) return quote + 1
      from = quote + 1
    }
  }

  private fun skipContainer() {
    val text = text
    val limit = limit
    var index = pos
    var depth = 0
    while (index < limit) {
      val char = text[index]
      if (char == '"') {
        index = stringEnd(text, index, limit)
        continue
      }
      if (char == '{' || char == '[') {
        depth++
      } else if (char == '}' || char == ']') {
        depth--
        if (depth == 0) {
          pos = index + 1
          return
        }
      }
      index++
    }
    pos = index
    fail("unterminated value")
  }

  /** Requires only whitespace up to [limit], so trailing garbage is not silently accepted. */
  fun expectEnd() {
    if (skipWhitespace() != END_OF_TEXT) fail("trailing content")
  }

  companion object {
    const val END = -1
    const val UNKNOWN = -2
    private const val END_OF_TEXT = -1
  }
}

/** Parses `YYYY-MM-DDTHH:MM:SS[.fff…](Z|±HH:MM)` from a range of a larger text without copying it. */
internal object IsoTime {
  fun parse(text: String, start: Int, end: Int): Long {
    if (end - start < 20) return Timestamp.MALFORMED
    val year = digits(text, start, 4)
    val month = digits(text, start + 5, 2)
    val day = digits(text, start + 8, 2)
    val hour = digits(text, start + 11, 2)
    val minute = digits(text, start + 14, 2)
    val second = digits(text, start + 17, 2)
    if (year < 0 || month < 0 || day < 0 || hour < 0 || minute < 0 || second < 0) return Timestamp.MALFORMED
    val separator = text[start + 10]
    if (text[start + 4] != '-' || text[start + 7] != '-' || (separator != 'T' && separator != 't' && separator != ' ')) return Timestamp.MALFORMED
    if (text[start + 13] != ':' || text[start + 16] != ':') return Timestamp.MALFORMED
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return Timestamp.MALFORMED
    var index = start + 19
    var millis = 0
    if (text[index] == '.') {
      index++
      var scale = 100
      while (index < end && text[index] in '0'..'9') {
        millis += (text[index] - '0') * scale
        scale /= 10
        index++
      }
    }
    if (index >= end) return Timestamp.MALFORMED
    val offsetMinutes =
      when (text[index]) {
        'Z', 'z' -> {
          index++
          0
        }
        '+', '-' -> {
          val sign = if (text[index] == '-') -1 else 1
          if (index + 3 > end) return Timestamp.MALFORMED
          val offsetHour = digits(text, index + 1, 2)
          val colon = index + 3 < end && text[index + 3] == ':'
          val minuteStart = if (colon) index + 4 else index + 3
          if (minuteStart + 2 != end) return Timestamp.MALFORMED
          val offsetMinute = digits(text, minuteStart, 2)
          if (offsetHour < 0 || offsetMinute < 0) return Timestamp.MALFORMED
          index = end
          sign * (offsetHour * 60 + offsetMinute)
        }
        else -> return Timestamp.MALFORMED
      }
    if (index != end) return Timestamp.MALFORMED
    val days = daysFromCivil(year, month, day)
    return ((days * 86_400L + hour * 3_600L + minute * 60L + second) - offsetMinutes * 60L) * 1_000L + millis
  }

  private fun digits(text: String, start: Int, count: Int): Int {
    var value = 0
    for (index in start until start + count) {
      val digit = text[index] - '0'
      if (digit < 0 || digit > 9) return -1
      value = value * 10 + digit
    }
    return value
  }

  private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = (if (month <= 2) year - 1 else year).toLong()
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
  }
}
