package dev.deepu.fast.core.persist

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
@OptIn(ExperimentalAtomicApi::class)
class BlobWriter(private val format: Int, capacity: Int = 256) {
  private var buffer = borrow(maxOf(capacity, 8))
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
    val len = value.length
    var ascii = 0
    while (ascii < len && value[ascii].code < 0x80) ascii++
    if (ascii == len) {
      count(len)
      ensure(len)
      val dst = buffer
      var pos = position
      for (i in 0 until len) dst[pos++] = value[i].code.toByte()
      position = pos
      return
    }
    writeUtf8(value, ascii)
  }

  private fun writeUtf8(value: String, firstNonAscii: Int) {
    val len = value.length
    var bytes = firstNonAscii
    var index = firstNonAscii
    while (index < len) {
      val unit = value[index]
      bytes +=
        when {
          unit.code < 0x80 -> 1
          unit.code < 0x800 -> 2
          unit.isHighSurrogate() && index + 1 < len && value[index + 1].isLowSurrogate() -> 4.also { index++ }
          else -> 3
        }
      index++
    }
    count(bytes)
    ensure(bytes)
    val dst = buffer
    var pos = position
    for (i in 0 until firstNonAscii) dst[pos++] = value[i].code.toByte()
    index = firstNonAscii
    while (index < len) {
      val unit = value[index].code
      when {
        unit < 0x80 -> dst[pos++] = unit.toByte()
        unit < 0x800 -> {
          dst[pos++] = (0xC0 or (unit shr 6)).toByte()
          dst[pos++] = (0x80 or (unit and 0x3F)).toByte()
        }
        value[index].isHighSurrogate() && index + 1 < len && value[index + 1].isLowSurrogate() -> {
          val point = 0x10000 + ((unit - 0xD800) shl 10) + (value[++index].code - 0xDC00)
          dst[pos++] = (0xF0 or (point shr 18)).toByte()
          dst[pos++] = (0x80 or ((point shr 12) and 0x3F)).toByte()
          dst[pos++] = (0x80 or ((point shr 6) and 0x3F)).toByte()
          dst[pos++] = (0x80 or (point and 0x3F)).toByte()
        }
        else -> {
          dst[pos++] = (0xE0 or (unit shr 12)).toByte()
          dst[pos++] = (0x80 or ((unit shr 6) and 0x3F)).toByte()
          dst[pos++] = (0x80 or (unit and 0x3F)).toByte()
        }
      }
      index++
    }
    position = pos
  }

  fun <T : Any> nullable(value: T?, write: BlobWriter.(T) -> Unit) {
    bool(value != null)
    if (value != null) write(value)
  }

  fun <T> list(values: List<T>, write: BlobWriter.(T) -> Unit) {
    count(values.size)
    for (value in values) write(value)
  }

  /** Finishes the writer: its storage goes back to the pool, so nothing may be written after. */
  fun toBlob(): Blob {
    val buf = buffer
    check(buf !== FINISHED) { "blob writer already finished" }
    val out = buf.copyOf(position)
    buffer = FINISHED
    if (buf.size <= SCRATCH_MAX) scratch.store(buf)
    return Blob.adopt(out)
  }

  private fun byte(value: Int) {
    ensure(1)
    buffer[position++] = value.toByte()
  }

  private fun ensure(extra: Int) {
    if (position + extra <= buffer.size) return
    check(buffer !== FINISHED) { "blob writer already finished" }
    buffer = buffer.copyOf(maxOf(buffer.size * 2, position + extra))
  }

  internal companion object {
    const val MAGIC = 0xB7
    private const val SCRATCH_MAX = 262_144
    private val FINISHED = ByteArray(0)
    private val scratch = AtomicReference<ByteArray?>(null)

    private fun borrow(minCap: Int): ByteArray =
      scratch.exchange(null)?.takeIf { it.size >= minCap } ?: ByteArray(minCap)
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
      else -> fail("bad boolean")
    }

  fun int(): Int {
    val value = long()
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) fail("int out of range")
    return value.toInt()
  }

  fun long(): Long {
    var bits = 0L
    var shift = 0
    while (true) {
      val next = byte()
      if (shift == 63 && next > 1) fail("varint overflows 64 bits")
      bits = bits or ((next and 0x7F).toLong() shl shift)
      if (next and 0x80 == 0) {
        if (next == 0 && shift > 0) fail("overlong varint")
        break
      }
      shift += 7
    }
    return (bits ushr 1) xor -(bits and 1)
  }

  /** A length no larger than [max] and no larger than the bytes left, checked before anything is allocated for it. */
  fun count(max: Int = Int.MAX_VALUE): Int {
    val value = long()
    if (value < 0 || value > max || value > buffer.size - position) failCount(value)
    return value.toInt()
  }

  fun <E : StableCode> code(entries: List<E>): E {
    val code = int()
    for (index in entries.indices) {
      val entry = entries[index]
      if (entry.code == code) return entry
    }
    failCode(code)
  }

  fun string(): String {
    val length = count()
    val start = position
    val end = start + length
    val buf = buffer
    var ascii = start
    while (ascii < end && buf[ascii] >= 0) ascii++
    if (ascii == end) {
      position = end
      return buf.decodeToString(start, end)
    }
    return decodeUtf8(start, ascii, end)
  }

  private fun decodeUtf8(start: Int, ascii: Int, end: Int): String {
    val buf = buffer
    val out = CharArray(end - start)
    var size = 0
    var pos = start
    while (pos < ascii) out[size++] = buf[pos++].toInt().toChar()
    while (pos < end) {
      val lead = buf[pos++].toInt() and 0xFF
      val unit =
        when {
          lead < 0x80 -> lead
          lead and 0xE0 == 0xC0 -> {
            if (pos >= end) fail("truncated string")
            val c1 = buf[pos++].toInt() and 0xFF
            if (c1 and 0xC0 != 0x80) fail("bad continuation byte")
            val decoded = ((lead and 0x1F) shl 6) or (c1 and 0x3F)
            if (decoded < 0x80) fail("overlong string byte")
            decoded
          }
          lead and 0xF0 == 0xE0 -> {
            if (pos + 1 >= end) fail("truncated string")
            val c1 = buf[pos++].toInt() and 0xFF
            val c2 = buf[pos++].toInt() and 0xFF
            if ((c1 and 0xC0 != 0x80) || (c2 and 0xC0 != 0x80)) fail("bad continuation byte")
            val decoded = ((lead and 0x0F) shl 12) or ((c1 and 0x3F) shl 6) or (c2 and 0x3F)
            if (decoded < 0x800) fail("overlong string byte")
            if (decoded in 0xDC00..0xDFFF && size > 0 && out[size - 1].isHighSurrogate()) fail("surrogate pair split in two")
            decoded
          }
          lead and 0xF8 == 0xF0 -> {
            if (pos + 2 >= end) fail("truncated string")
            val c1 = buf[pos++].toInt() and 0xFF
            val c2 = buf[pos++].toInt() and 0xFF
            val c3 = buf[pos++].toInt() and 0xFF
            if ((c1 and 0xC0 != 0x80) || (c2 and 0xC0 != 0x80) || (c3 and 0xC0 != 0x80)) fail("bad continuation byte")
            val point = ((lead and 0x07) shl 18) or ((c1 and 0x3F) shl 12) or ((c2 and 0x3F) shl 6) or (c3 and 0x3F)
            if (point < 0x10000 || point > 0x10FFFF) fail("bad code point")
            out[size++] = (0xD800 + ((point - 0x10000) shr 10)).toChar()
            0xDC00 + ((point - 0x10000) and 0x3FF)
          }
          else -> fail("bad string byte")
        }
      out[size++] = unit.toChar()
    }
    position = pos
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
    if (position != buffer.size) failTrailing()
  }

  private fun byte(): Int {
    if (position >= buffer.size) fail("truncated")
    return buffer[position++].toInt() and 0xFF
  }

  private fun fail(message: String): Nothing = throw BlobFormatException(message)

  private fun failCount(value: Long): Nothing = throw BlobFormatException("count $value out of bounds")

  private fun failCode(code: Int): Nothing = throw BlobFormatException("unknown code $code")

  private fun failTrailing(): Nothing = throw BlobFormatException("${buffer.size - position} trailing bytes")
}
