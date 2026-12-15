package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader
import dev.deepu.fast.core.persist.BlobWriter

/**
 * The stored code of each entry of an enum: its position in [order]. Entries are only ever added at
 * the end of [order], so renaming or reordering the enum never changes what an old blob decodes to.
 */
internal class Codes<E : Enum<E>>(private val order: List<E>, entries: List<E>) {
  private val codeOf = IntArray(entries.size) { UNLISTED }

  init {
    for ((code, entry) in order.withIndex()) codeOf[entry.ordinal] = code
    val unlisted = entries.filter { codeOf[it.ordinal] == UNLISTED }
    require(unlisted.isEmpty()) { "no stored code for $unlisted" }
  }

  fun code(entry: E): Int = codeOf[entry.ordinal]

  fun entry(code: Int): E = order.getOrNull(code) ?: throw BlobFormatException("unknown code $code")

  private companion object {
    const val UNLISTED = -1
  }
}

private const val FIRST_WRITE_OF_ID = 0

internal inline fun <reified E : Enum<E>> codes(vararg order: E): Codes<E> = Codes(order.asList(), enumValues<E>().asList())

/** Writes model fields. An id is written whole once and by its index afterwards, so a thread's ids cost their bytes once. */
internal class Out(capacity: Int, idCapacity: Int = 64) {
  val w = BlobWriter(ModelBlobs.FORMAT, capacity)
  private val ids = HashMap<String, Int>(idCapacity)

  fun bool(value: Boolean) = w.bool(value)

  fun int(value: Int) = w.int(value)

  fun long(value: Long) = w.long(value)

  fun str(value: String) = w.string(value)

  fun time(value: Timestamp) = w.long(value.epochMs)

  fun text(value: TextChunks) = w.string(value.toString())

  fun detail(value: Detail) = w.bool(value != Detail.Full)

  fun <E : Enum<E>> code(codes: Codes<E>, value: E) = w.int(codes.code(value))

  fun id(value: String) {
    val known = ids[value]
    if (known != null) {
      w.int(known + 1)
      return
    }
    w.int(FIRST_WRITE_OF_ID)
    w.string(value)
    ids[value] = ids.size
  }

  fun optId(value: String?) {
    w.bool(value != null)
    if (value != null) id(value)
  }

  fun opt(value: String?) {
    w.bool(value != null)
    if (value != null) w.string(value)
  }

  fun optInt(value: Int?) {
    w.bool(value != null)
    if (value != null) w.int(value)
  }

  fun optLong(value: Long?) {
    w.bool(value != null)
    if (value != null) w.long(value)
  }

  inline fun <T> list(values: List<T>, write: (T) -> Unit) {
    w.count(values.size)
    for (index in values.indices) write(values[index])
  }

  inline fun <V : Any> records(map: RecordMap<V>, crossinline write: (V) -> Unit) {
    w.count(map.size)
    map.forEach { write(it) }
  }
}

internal class In(val r: BlobReader, idCapacity: Int = 64) {
  private val ids = ArrayList<String>(idCapacity)

  fun bool(): Boolean = r.bool()

  fun int(): Int = r.int()

  fun long(): Long = r.long()

  fun str(): String = r.string()

  fun time(): Timestamp = Timestamp(r.long())

  fun text(): TextChunks = TextChunks.of(r.string())

  fun detail(): Detail = if (r.bool()) Detail.ClippedIdle else Detail.Full

  fun <E : Enum<E>> code(codes: Codes<E>): E = codes.entry(r.int())

  fun id(): String {
    val reference = r.int()
    if (reference == FIRST_WRITE_OF_ID) return r.string().also { ids += it }
    return ids.getOrNull(reference - 1) ?: throw BlobFormatException("unknown id $reference")
  }

  fun optId(): String? = if (r.bool()) id() else null

  fun opt(): String? = if (r.bool()) r.string() else null

  fun optInt(): Int? = if (r.bool()) r.int() else null

  fun optLong(): Long? = if (r.bool()) r.long() else null

  inline fun <T> list(read: () -> T): List<T> {
    val size = r.count()
    if (size == 0) return emptyList()
    val out = ArrayList<T>(size)
    repeat(size) { out += read() }
    return out
  }

  inline fun <V : Any> records(read: () -> V, key: (V) -> String): RecordMap<V> {
    val size = r.count()
    if (size == 0) return RecordMap.empty()
    val out = LinkedHashMap<String, V>(size * 4 / 3 + 1)
    repeat(size) {
      val value = read()
      out[key(value)] = value
    }
    return RecordMap.owning(out)
  }
}
