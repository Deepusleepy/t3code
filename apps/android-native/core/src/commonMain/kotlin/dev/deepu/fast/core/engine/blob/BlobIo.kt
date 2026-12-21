package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.domain.Detail
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader
import dev.deepu.fast.core.persist.BlobWriter
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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

@OptIn(ExperimentalAtomicApi::class)
internal class Out(capacity: Int, format: Int = ModelBlobs.FORMAT) {
  val w = BlobWriter(format, capacity)
  private var table: IdTable? = null
  private var idSize = 0

  fun finish(): Blob {
    val held = table
    if (held != null) {
      table = null
      if (held.keys.size <= MAX_POOLED_IDS) {
        held.keys.fill(null)
        idPool.store(held)
      }
    }
    return w.toBlob()
  }

  fun bool(value: Boolean) = w.bool(value)

  fun int(value: Int) = w.int(value)

  fun long(value: Long) = w.long(value)

  fun str(value: String) = w.string(value)

  fun time(value: Timestamp) = w.long(value.epochMs)

  fun text(value: TextChunks) = w.string(value.toString())

  fun detail(value: Detail) = w.bool(value != Detail.Full)

  fun <E : Enum<E>> code(codes: Codes<E>, value: E) = w.int(codes.code(value))

  fun id(value: String) {
    val current = table ?: (idPool.exchange(null) ?: IdTable(arrayOfNulls(64), IntArray(64))).also { table = it }
    val keys = current.keys
    val vals = current.vals
    val mask = keys.size - 1
    val h = value.hashCode()
    var slot = (h xor (h ushr 16)) and mask
    while (true) {
      val existing = keys[slot]
      if (existing == null) {
        w.int(FIRST_WRITE_OF_ID)
        w.string(value)
        val idx = idSize++
        keys[slot] = value
        vals[slot] = idx
        if (idSize * 4 >= keys.size * 3) rehashIds(current)
        return
      }
      if (existing == value) {
        w.int(vals[slot] + 1)
        return
      }
      slot = (slot + 1) and mask
    }
  }

  private fun rehashIds(current: IdTable) {
    val oldKeys = current.keys
    val oldVals = current.vals
    val nextCap = oldKeys.size * 2
    val nextKeys = arrayOfNulls<String>(nextCap)
    val nextVals = IntArray(nextCap)
    val nextMask = nextCap - 1
    for (i in oldKeys.indices) {
      val k = oldKeys[i] ?: continue
      val h = k.hashCode()
      var slot = (h xor (h ushr 16)) and nextMask
      while (nextKeys[slot] != null) slot = (slot + 1) and nextMask
      nextKeys[slot] = k
      nextVals[slot] = oldVals[i]
    }
    current.keys = nextKeys
    current.vals = nextVals
  }

  private class IdTable(var keys: Array<String?>, var vals: IntArray)

  private companion object {
    const val MAX_POOLED_IDS = 4096
    val idPool = AtomicReference<IdTable?>(null)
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

internal class In(val r: BlobReader) {
  private val ids = ArrayList<String>(64)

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
    val out = RecordMap.Builder<V>(size)
    repeat(size) {
      val value = read()
      out.put(key(value), value)
    }
    return out.build()
  }
}
