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
open class KeyTable(private val label: String = "") {
  private val names = ArrayList<String>()
  private val ignored = ArrayList<String>()
  private val lenient = ArrayList<String>()
  private var requiredKeys = 0L

  @Volatile private var index: Index? = null

  val read: List<String>
    get() = names

  val skipped: List<String>
    get() = ignored

  /** The read keys a record must carry. The drift test holds them to upstream's required set. */
  val requiredNames: List<String>
    get() = names.filterIndexed { key, _ -> key < Long.SIZE_BITS && requiredKeys and (1L shl key) != 0L }

  /** Required upstream but read leniently here: absent reads as a default instead of a fault. */
  val toleratedNames: List<String>
    get() = lenient

  protected fun key(name: String): Int {
    names.add(name)
    return names.size - 1
  }

  protected fun required(name: String): Int {
    val key = key(name)
    check(key < Long.SIZE_BITS) { "$label.$name: a required key must be one of the first ${Long.SIZE_BITS}" }
    requiredKeys = requiredKeys or (1L shl key)
    return key
  }

  /** A timestamp the contract requires. Timestamps are lenient: absent or malformed is a value. */
  protected fun time(name: String): Int = defaulted(name)

  protected fun defaulted(name: String): Int = key(name).also { lenient.add(name) }

  protected fun skip(vararg skipped: String) {
    ignored.addAll(skipped)
  }

  internal fun checkRequired(seen: Long) {
    val missing = requiredKeys and seen.inv()
    if (missing != 0L) throw WireFault("missing $label.${names[missing.countTrailingZeroBits()]}")
  }

  fun nameOf(key: Int): String = names[key]

  internal fun find(text: String, start: Int, end: Int, hash: Int): Int {
    val built = index ?: Index(names).also { index = it }
    val slots = built.slots
    val keys = built.keys
    val mask = built.mask
    val len = end - start
    var slot = hash and mask
    while (true) {
      val name = keys[slot] ?: return JsonReader.UNKNOWN
      if (name.length == len && text.regionMatches(start, name, 0, len)) return slots[slot]
      slot = (slot + 1) and mask
    }
  }

  private class Index(names: List<String>) {
    val mask: Int
    val slots: IntArray
    val keys: Array<String?>

    init {
      var capacity = 4
      while (capacity < names.size * 2) capacity = capacity shl 1
      mask = capacity - 1
      slots = IntArray(capacity) { EMPTY }
      keys = arrayOfNulls(capacity)
      for (position in names.indices) {
        val name = names[position]
        var slot = hashOf(name) and mask
        while (slots[slot] != EMPTY) slot = (slot + 1) and mask
        slots[slot] = position
        keys[slot] = name
      }
    }
  }

  internal companion object {
    private const val EMPTY = -1

    fun of(vararg names: String): KeyTable =
      KeyTable().apply { for (name in names) key(name) }

    private fun hashOf(name: String): Int {
      var hash = 0
      for (char in name) hash = hash * 31 + char.code
      return hash
    }
  }
}

internal inline fun JsonReader.readMembers(keys: KeyTable, member: (key: Int) -> Unit) {
  beginObject()
  var seen = 0L
  while (true) {
    val key = nextKey(keys)
    if (key == JsonReader.END) break
    if (key < 0) {
      skipValue()
      continue
    }
    if (key < Long.SIZE_BITS) seen = seen or (1L shl key)
    member(key)
  }
  keys.checkRequired(seen)
}

internal fun JsonReader.stringOrSkipped(): String? = if (isString()) readString() else null.also { skipValue() }

/** A cache of recently read strings, so an id repeated across records is one object. */
class StringPool(private val initialCapacity: Int = 256, private val grow: Boolean = false) {
  private var entries: Array<String?>? = null
  private var mask = initialCapacity - 1
  private var count = 0

  init {
    require(initialCapacity > 0 && initialCapacity and mask == 0) { "capacity must be a power of two" }
  }

  fun take(text: String, start: Int, end: Int, hash: Int): String {
    val table = entries ?: arrayOfNulls<String>(initialCapacity).also { entries = it }
    val len = end - start
    if (!grow) {
      val slot = (hash xor (hash ushr 16)) and mask
      val held = table[slot]
      if (held != null && held.length == len && text.regionMatches(start, held, 0, len)) return held
      return text.substring(start, end).also { table[slot] = it }
    }
    var slot = (hash xor (hash ushr 16)) and mask
    while (true) {
      val held = table[slot]
      if (held == null) {
        val created = text.substring(start, end)
        table[slot] = created
        if (++count * 4 >= table.size * 3) rehash()
        return created
      }
      if (held.length == len && text.regionMatches(start, held, 0, len)) return held
      slot = (slot + 1) and mask
    }
  }

  private fun rehash() {
    val old = entries ?: return
    val next = arrayOfNulls<String>(old.size * 2)
    val nextMask = next.size - 1
    for (item in old) {
      if (item == null) continue
      val hash = item.hashCode()
      var slot = (hash xor (hash ushr 16)) and nextMask
      while (next[slot] != null) slot = (slot + 1) and nextMask
      next[slot] = item
    }
    entries = next
    mask = nextMask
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

  private var start: Int = start
  private var openers = CharArray(16)
  private var scratch: StringBuilder? = null
  private var strings: StringPool? = null

  internal fun poolStrings(): JsonReader = apply { strings = StringPool(64) }

  fun reset(text: String, start: Int = 0, end: Int = text.length) {
    strings = null
    this.text = text
    this.start = start
    pos = start
    limit = end
  }

  /** Drops the text so an idle reader does not keep the last frame alive. */
  fun release() {
    reset("")
    val held = scratch
    if (held != null) {
      if (held.capacity() > SCRATCH_LIMIT) scratch = null else held.setLength(0)
    }
  }

  fun fail(message: String): Nothing = throw WireFault("$message at $pos")

  internal fun missing(keys: KeyTable, index: Int): Nothing = fail("missing ${keys.nameOf(index)}")

  private fun skipWhitespace(): Int {
    val text = text
    val limit = limit
    var index = pos
    if (index < limit) {
      val first = text[index]
      if (first > ' ') return first.code
      while (index < limit) {
        val char = text[index]
        if (char != ' ' && char != '\n' && char != '\r' && char != '\t') {
          pos = index
          return char.code
        }
        index++
      }
    }
    pos = index
    return END_OF_TEXT
  }

  fun beginObject() {
    if (skipWhitespace() != '{'.code) fail("expected object")
    pos++
  }

  /** The next member's key in [keys], [UNKNOWN] for any other key, or [END] once the object closes. */
  fun nextKey(keys: KeyTable): Int {
    val char = stepPastSeparator('{', '}')
    if (char == '}'.code) {
      pos++
      return END
    }
    if (char != '"'.code) fail("expected key")
    val text = text
    val limit = limit
    val start = pos + 1
    var index = start
    var hash = 0
    var escaped = false
    while (true) {
      if (index >= limit) {
        pos = index
        fail("unterminated key")
      }
      val current = text[index]
      if (current == '"') break
      if (current == '\\') {
        escaped = true
        index++
      }
      hash = hash * 31 + current.code
      index++
    }
    val end = index++
    if (index < limit && text[index] == ':') pos = index + 1 else skipColon(index)
    return if (escaped) UNKNOWN else keys.find(text, start, end, hash)
  }

  /** Reads the next object member key as a String, or null when the object closes. */
  fun nextKeyString(): String? {
    val char = stepPastSeparator('{', '}')
    if (char == '}'.code) {
      pos++
      return null
    }
    if (char != '"'.code) fail("expected key")
    val key = readString()
    if (skipWhitespace() != ':'.code) fail("expected colon")
    pos++
    return key
  }

  private fun skipColon(from: Int) {
    pos = from
    if (skipWhitespace() != ':'.code) fail("expected colon")
    pos++
  }

  /**
   * Scans the members of the object at the reader and hands [context] each key [keys] names, with the
   * reader at that key's value. [context] reads the value or leaves it to be skipped, and answers true
   * once it holds every member it needs, which ends the scan. The reader then stands at the object again,
   * so the caller decodes it in one forward pass that already knows what the scan found.
   */
  inline fun prescan(keys: KeyTable, crossinline context: (key: Int) -> Boolean) {
    peek()
    val open = pos
    beginObject()
    while (true) {
      val key = nextKey(keys)
      if (key == END) break
      if (key < 0) {
        skipValue()
        continue
      }
      peek()
      val value = pos
      if (context(key)) break
      if (pos == value) skipValue()
    }
    pos = open
  }

  fun beginArray() {
    if (skipWhitespace() != '['.code) fail("expected array")
    pos++
  }

  fun nextElement(): Boolean {
    val char = stepPastSeparator('[', ']')
    if (char == ']'.code) {
      pos++
      return false
    }
    if (char == END_OF_TEXT) fail("unterminated array")
    return true
  }

  private fun stepPastSeparator(open: Char, close: Char): Int {
    val char = skipWhitespace()
    val p = pos
    if (char == ','.code && p > start) {
      val prev = text[p - 1]
      if (prev > ' ' && prev != open) {
        pos = p + 1
        val next = skipWhitespace()
        if (next == close.code || next == ','.code) fail("expected value")
        return next
      }
    }
    val first = previousSignificant() == open.code
    if (first) {
      if (char == ','.code) fail("expected value")
      return char
    }
    if (char == close.code) return char
    if (char != ','.code) fail(if (char == END_OF_TEXT) "unterminated container" else "expected comma")
    pos++
    val next = skipWhitespace()
    if (next == close.code || next == ','.code) fail("expected value")
    return next
  }

  private fun previousSignificant(): Int {
    var index = pos - 1
    while (index >= start) {
      val char = text[index]
      if (char != ' ' && char != '\n' && char != '\r' && char != '\t') return char.code
      index--
    }
    return END_OF_TEXT
  }

  fun peek(): Int = skipWhitespace()

  fun isString(): Boolean = skipWhitespace() == '"'.code

  fun isNumber(): Boolean {
    val char = skipWhitespace()
    return char == '-'.code || (char >= '0'.code && char <= '9'.code)
  }

  fun isBoolean(): Boolean {
    val char = skipWhitespace()
    return char == 't'.code || char == 'f'.code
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

  /** A JSON integer. A fraction, or a value past the range of a Long, is a fault; `3.0` and `2.5e2` are whole and read. */
  fun readLong(): Long {
    skipWhitespace()
    val text = text
    val limit = limit
    val start = pos
    var index = start
    val negative = index < limit && text[index] == '-'
    if (negative) index++
    val digits = index
    val bound = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
    var accumulated = 0L
    var overflow = false
    while (index < limit) {
      val digit = text[index] - '0'
      if (digit < 0 || digit > 9) break
      if (accumulated < bound / 10 || accumulated * 10 < bound + digit) overflow = true
      accumulated = accumulated * 10 - digit
      index++
    }
    if (index == digits) fail("expected number")
    if (index < limit && (text[index] == '.' || text[index] == 'e' || text[index] == 'E')) {
      while (index < limit && text[index].isNumberTail()) index++
      pos = index
      return wholeOf(text.substring(start, index).toDoubleOrNull() ?: fail("malformed number"))
    }
    if (overflow) fail("integer out of range")
    pos = index
    return if (negative) accumulated else -accumulated
  }

  private fun wholeOf(value: Double): Long {
    if (value.isNaN() || value.isInfinite() || value != kotlin.math.floor(value)) fail("expected an integer")
    if (value < -9.223372036854776E18 || value >= 9.223372036854776E18) fail("integer out of range")
    return value.toLong()
  }

  private fun Char.isNumberTail() = this in '0'..'9' || this == '.' || this == 'e' || this == 'E' || this == '+' || this == '-'

  /** A whole number, or null after skipping any other value. For records whose shape this build does not know. */
  fun readWholeOrNull(): Long? {
    if (!isNumber()) return null.also { skipValue() }
    val start = pos
    skipValue()
    return text.substring(start, pos).toLongOrNull()
  }

  fun readInt(): Int {
    val value = readLong()
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) fail("integer out of range")
    return value.toInt()
  }

  /** A sequence, offset or count: a whole number that is never negative. */
  fun readCount(): Long {
    val value = readLong()
    if (value < 0) fail("expected a non-negative integer")
    return value
  }

  fun readIndex(): Int {
    val value = readInt()
    if (value < 0) fail("expected a non-negative integer")
    return value
  }

  fun readString(): String {
    strings?.let { return readPooled(it) }
    if (skipWhitespace() != '"'.code) fail("expected string")
    val text = text
    val limit = limit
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
    val text = text
    val limit = limit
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
    val out = scratch ?: StringBuilder(256).also { scratch = it }
    out.setLength(0)
    out.append(text, start, firstEscape)
    var index = firstEscape
    val text = text
    val limit = limit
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
    val text = text
    val limit = limit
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
    val text = text
    val limit = limit
    val from = pos
    val first = text[from]
    if (first != '-' && first != 't' && first != 'f' && first != 'n' && (first < '0' || first > '9')) fail("expected value")
    var index = from + 1
    while (index < limit) {
      val char = text[index]
      if (char == ',' || char == '}' || char == ']' || char == ' ' || char == '\n' || char == '\r' || char == '\t') break
      index++
    }
    pos = index
  }

  private fun skipString() {
    pos = stringEnd(text, pos, limit)
  }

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
    var openers = this.openers
    var index = pos
    var depth = 0
    while (index < limit) {
      val char = text[index]
      if (char == '"') {
        index = stringEnd(text, index, limit)
        continue
      }
      if (char >= '[') {
        if (char == '{' || char == '[') {
          if (depth == openers.size) {
            openers = openers.copyOf(depth * 2)
            this.openers = openers
          }
          openers[depth++] = char
        } else if (char == '}' || char == ']') {
          if (openers[--depth] != (if (char == '}') '{' else '[')) {
            pos = index
            fail("mismatched bracket")
          }
          if (depth == 0) {
            pos = index + 1
            return
          }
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
    private const val SCRATCH_LIMIT = 8_192
  }
}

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
