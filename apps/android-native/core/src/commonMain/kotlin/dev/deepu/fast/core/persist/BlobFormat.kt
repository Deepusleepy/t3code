package dev.deepu.fast.core.persist

/** A value stored by a code that never changes, so reordering or adding entries cannot change what old blobs decode to. */
interface StableCode {
  val code: Int
}

/** The blob is from another format version, truncated, or not a blob. Cached data like this is a miss, not an error. */
class BlobFormatException(message: String) : IllegalArgumentException(message)

/**
 * Writes the compact binary form behind cache blobs: a header naming [format], then zigzag varints,
 * strings that round-trip every UTF-16 sequence (lone surrogates included), stable codes, and one
 * nullable rule for every type. Bump [format] whenever any codec's layout changes.
 */
class BlobWriter(private val format: Int, capacity: Int = 256) {
  private var buffer = ByteArray(maxOf(capacity, 8))
  private var position = 0

  init {
    byte(MAGIC)
    long(format.toLong())
  }

  fun bool(value: Boolean) = byte(if (value) 1 else 0)

  fun int(value: Int) = long(value.toLong())

  fun long(value: Long) {
    var bits = (value shl 1) xor (value shr 63)
    if (position + 10 > buffer.size) ensure(10)
    while (bits and 0x7FL.inv() != 0L) {
      buffer[position++] = ((bits and 0x7F) or 0x80).toByte()
      bits = bits ushr 7
    }
    buffer[position++] = bits.toByte()
  }

  fun count(value: Int) {
    require(value >= 0) { "negative count" }
    long(value.toLong())
  }

  fun code(value: StableCode) = int(value.code)

  fun string(value: String) {
    var bytes = 0
    var index = 0
    while (index < value.length) {
      val unit = value[index]
      bytes +=
        when {
          unit.code < 0x80 -> 1
          unit.code < 0x800 -> 2
          unit.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> 4.also { index++ }
          else -> 3
        }
      index++
    }
    count(bytes)
    ensure(bytes)
    if (bytes == value.length) {
      for (unit in value) buffer[position++] = unit.code.toByte()
      return
    }
    index = 0
    while (index < value.length) {
      val unit = value[index].code
      when {
        unit < 0x80 -> buffer[position++] = unit.toByte()
        unit < 0x800 -> {
          buffer[position++] = (0xC0 or (unit shr 6)).toByte()
          buffer[position++] = (0x80 or (unit and 0x3F)).toByte()
        }
        value[index].isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> {
          val point = 0x10000 + ((unit - 0xD800) shl 10) + (value[++index].code - 0xDC00)
          buffer[position++] = (0xF0 or (point shr 18)).toByte()
          buffer[position++] = (0x80 or ((point shr 12) and 0x3F)).toByte()
          buffer[position++] = (0x80 or ((point shr 6) and 0x3F)).toByte()
          buffer[position++] = (0x80 or (point and 0x3F)).toByte()
        }
        else -> {
          buffer[position++] = (0xE0 or (unit shr 12)).toByte()
          buffer[position++] = (0x80 or ((unit shr 6) and 0x3F)).toByte()
          buffer[position++] = (0x80 or (unit and 0x3F)).toByte()
        }
      }
      index++
    }
  }

  fun <T : Any> nullable(value: T?, write: BlobWriter.(T) -> Unit) {
    bool(value != null)
    if (value != null) write(value)
  }

  fun <T> list(values: List<T>, write: BlobWriter.(T) -> Unit) {
    count(values.size)
    for (value in values) write(value)
  }

  fun toBlob(): Blob = Blob.adopt(if (position == buffer.size) buffer else buffer.copyOf(position))

  private fun byte(value: Int) {
    ensure(1)
    buffer[position++] = value.toByte()
  }

  private fun ensure(extra: Int) {
    if (position + extra <= buffer.size) return
    buffer = buffer.copyOf(maxOf(buffer.size * 2, position + extra))
  }

  internal companion object {
    const val MAGIC = 0xB7
  }
}

/** Reads a [BlobWriter] blob. Every malformed input ends in [BlobFormatException], never an out-of-bounds read or an oversized allocation. */
class BlobReader(blob: Blob, format: Int) {
  private val buffer = blob.shared()
  private var position = 0

  init {
    if (buffer.isEmpty() || (buffer[position++].toInt() and 0xFF) != BlobWriter.MAGIC) throw BlobFormatException("not a cache blob")
    val found = long()
    if (found != format.toLong()) throw BlobFormatException("blob format $found, expected $format")
  }

  fun bool(): Boolean =
    when (byte()) {
      0 -> false
      1 -> true
      else -> throw BlobFormatException("bad boolean")
    }

  fun int(): Int {
    val value = long()
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) throw BlobFormatException("int out of range")
    return value.toInt()
  }

  fun long(): Long {
    var bits = 0L
    var shift = 0
    while (true) {
      val next = byte()
      if (shift == 63 && next > 1) throw BlobFormatException("varint overflows 64 bits")
      bits = bits or ((next and 0x7F).toLong() shl shift)
      if (next and 0x80 == 0) {
        if (next == 0 && shift > 0) throw BlobFormatException("overlong varint")
        break
      }
      shift += 7
    }
    return (bits ushr 1) xor -(bits and 1)
  }

  /** A length no larger than [max] and no larger than the bytes left, checked before anything is allocated for it. */
  fun count(max: Int = Int.MAX_VALUE): Int {
    val value = long()
    if (value < 0 || value > max || value > buffer.size - position) throw BlobFormatException("count $value out of bounds")
    return value.toInt()
  }

  fun <E : StableCode> code(entries: List<E>): E {
    val code = int()
    for (index in entries.indices) {
      val entry = entries[index]
      if (entry.code == code) return entry
    }
    throw BlobFormatException("unknown code $code")
  }

  fun string(): String {
    val length = count()
    val start = position
    val end = start + length
    var ascii = start
    while (ascii < end && buffer[ascii] >= 0) ascii++
    if (ascii == end) {
      position = end
      return buffer.decodeToString(start, end)
    }
    val out = CharArray(length)
    var size = 0
    while (position < ascii) out[size++] = buffer[position++].toInt().toChar()
    while (position < end) {
      val lead = byte()
      val unit =
        when {
          lead < 0x80 -> lead
          lead and 0xE0 == 0xC0 -> (((lead and 0x1F) shl 6) or continuation(end)).also { if (it < 0x80) throw BlobFormatException("overlong string byte") }
          lead and 0xF0 == 0xE0 -> (((lead and 0x0F) shl 12) or (continuation(end) shl 6) or continuation(end)).also { if (it < 0x800) throw BlobFormatException("overlong string byte") }
          lead and 0xF8 == 0xF0 -> {
            val point = ((lead and 0x07) shl 18) or (continuation(end) shl 12) or (continuation(end) shl 6) or continuation(end)
            if (point < 0x10000 || point > 0x10FFFF) throw BlobFormatException("bad code point")
            out[size++] = (0xD800 + ((point - 0x10000) shr 10)).toChar()
            0xDC00 + ((point - 0x10000) and 0x3FF)
          }
          else -> throw BlobFormatException("bad string byte")
        }
      if (lead and 0xF0 == 0xE0 && unit in 0xDC00..0xDFFF && size > 0 && out[size - 1].isHighSurrogate()) throw BlobFormatException("surrogate pair split in two")
      out[size++] = unit.toChar()
    }
    return out.concatToString(0, size)
  }

  fun <T : Any> nullable(read: BlobReader.() -> T): T? = if (bool()) read() else null

  fun <T> list(max: Int = Int.MAX_VALUE, read: BlobReader.() -> T): List<T> {
    val size = count(max)
    val out = ArrayList<T>(size)
    repeat(size) { out += read() }
    return out
  }

  /** Call after the last field: trailing bytes mean the layout changed without a format bump. */
  fun end() {
    if (position != buffer.size) throw BlobFormatException("${buffer.size - position} trailing bytes")
  }

  private fun byte(): Int {
    if (position >= buffer.size) throw BlobFormatException("truncated")
    return buffer[position++].toInt() and 0xFF
  }

  private fun continuation(end: Int): Int {
    if (position >= end) throw BlobFormatException("truncated string")
    val next = byte()
    if (next and 0xC0 != 0x80) throw BlobFormatException("bad continuation byte")
    return next and 0x3F
  }
}
