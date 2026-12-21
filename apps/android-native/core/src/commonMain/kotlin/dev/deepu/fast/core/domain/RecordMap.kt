package dev.deepu.fast.core.domain

/**
 * An immutable id-keyed map in first-insertion order.
 */
class RecordMap<V : Any> private constructor(
  private val base: Base,
  private val recentKeys: Array<String>,
  private val recentSlots: ByteArray,
  private val recentValues: Array<Any>,
  private val recentInBase: Int,
  val size: Int,
) {
  val isEmpty: Boolean
    get() = size == 0

  @Suppress("UNCHECKED_CAST")
  operator fun get(id: String): V? {
    val at = recentIndexOf(id)
    val raw = if (at >= 0) recentValues[at] else base.get(id)
    return if (raw === TOMBSTONE) null else raw as V?
  }

  operator fun contains(id: String): Boolean = get(id) != null

  fun put(id: String, value: V): RecordMap<V> {
    val at = recentIndexOf(id)
    if (at >= 0) {
      val current = recentValues[at]
      if (current === value) return this
      if (current === TOMBSTONE) {
        val folded = foldWith(id, value)
        return RecordMap(folded, NO_KEYS, NO_SLOTS, NO_VALUES, 0, folded.size)
      }
      val values = recentValues.copyOf()
      values[at] = value
      return RecordMap(base, recentKeys, recentSlots, values, recentInBase, size)
    }
    val inBase = base.indexOf(id) >= 0
    val count = recentKeys.size
    if (count >= RECENT_CAP || (!inBase && count >= FOLD_NEW_AT)) {
      val folded = foldWith(id, value)
      return RecordMap(folded, NO_KEYS, NO_SLOTS, NO_VALUES, 0, folded.size)
    }
    val keys = recentKeys.copyOf(count + 1)
    keys[count] = id
    val slots = if (count == 0) ByteArray(SLOT_COUNT) else recentSlots.copyOf()
    var slot = slotOf(id)
    while (slots[slot] != NO_ENTRY) slot = (slot + 1) and SLOT_MASK
    slots[slot] = (count + 1).toByte()
    val values = recentValues.copyOf(count + 1)
    values[count] = value
    @Suppress("UNCHECKED_CAST")
    return RecordMap(base, keys as Array<String>, slots, values as Array<Any>, recentInBase + if (inBase) 1 else 0, size + if (inBase) 0 else 1)
  }

  fun remove(id: String): RecordMap<V> {
    val at = recentIndexOf(id)
    if (at >= 0) {
      if (recentValues[at] === TOMBSTONE) return this
      if (size == 1) return empty()
      val values = recentValues.copyOf()
      values[at] = TOMBSTONE
      return RecordMap(base, recentKeys, recentSlots, values, recentInBase, size - 1)
    }
    if (base.indexOf(id) < 0) return this
    if (size == 1) return empty()
    val count = recentKeys.size
    if (count >= RECENT_CAP) {
      val folded = foldWithout(id)
      return RecordMap(folded, NO_KEYS, NO_SLOTS, NO_VALUES, 0, folded.size)
    }
    val keys = recentKeys.copyOf(count + 1)
    keys[count] = id
    val slots = if (count == 0) ByteArray(SLOT_COUNT) else recentSlots.copyOf()
    var slot = slotOf(id)
    while (slots[slot] != NO_ENTRY) slot = (slot + 1) and SLOT_MASK
    slots[slot] = (count + 1).toByte()
    val values = recentValues.copyOf(count + 1)
    values[count] = TOMBSTONE
    @Suppress("UNCHECKED_CAST")
    return RecordMap(base, keys as Array<String>, slots, values as Array<Any>, recentInBase + 1, size - 1)
  }

  fun removeAll(ids: Set<String>): RecordMap<V> {
    if (ids.isEmpty() || isEmpty) return this
    var present = 0
    for (id in ids) if (get(id) != null) present++
    if (present == 0) return this
    if (present == size) return empty()
    val builder = Builder<V>(size - present)
    forEachEntry { key, value -> if (key !in ids) builder.put(key, value) }
    return builder.build()
  }

  @Suppress("UNCHECKED_CAST")
  fun forEach(action: (V) -> Unit) {
    val baseKeys = base.keys
    val baseValues = base.values
    if (recentInBase == 0) {
      for (i in baseValues.indices) action(baseValues[i] as V)
    } else {
      for (i in baseKeys.indices) {
        val at = recentIndexOf(baseKeys[i])
        val raw = if (at >= 0) recentValues[at] else baseValues[i]
        if (raw !== TOMBSTONE) action(raw as V)
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) {
        val raw = recentValues[at]
        if (raw !== TOMBSTONE && base.indexOf(recentKeys[at]) < 0) action(raw as V)
      }
    }
  }

  @Suppress("UNCHECKED_CAST")
  internal fun forEachEntry(action: (String, V) -> Unit) {
    val baseKeys = base.keys
    val baseValues = base.values
    if (recentInBase == 0) {
      for (i in baseKeys.indices) action(baseKeys[i], baseValues[i] as V)
    } else {
      for (i in baseKeys.indices) {
        val id = baseKeys[i]
        val at = recentIndexOf(id)
        val raw = if (at >= 0) recentValues[at] else baseValues[i]
        if (raw !== TOMBSTONE) action(id, raw as V)
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) {
        val raw = recentValues[at]
        if (raw !== TOMBSTONE) {
          val id = recentKeys[at]
          if (base.indexOf(id) < 0) action(id, raw as V)
        }
      }
    }
  }

  @Suppress("UNCHECKED_CAST")
  fun any(predicate: (V) -> Boolean): Boolean {
    val baseKeys = base.keys
    val baseValues = base.values
    if (recentInBase == 0) {
      for (i in baseValues.indices) if (predicate(baseValues[i] as V)) return true
    } else {
      for (i in baseKeys.indices) {
        val at = recentIndexOf(baseKeys[i])
        val raw = if (at >= 0) recentValues[at] else baseValues[i]
        if (raw !== TOMBSTONE && predicate(raw as V)) return true
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) {
        val raw = recentValues[at]
        if (raw !== TOMBSTONE && base.indexOf(recentKeys[at]) < 0 && predicate(raw as V)) return true
      }
    }
    return false
  }

  /**
   * Calls [action] with every id whose value may differ between [previous] and this map, and returns
   * true; returns false, calling nothing, when the two do not share the records they were folded from.
   */
  fun forEachPutSince(previous: RecordMap<V>, action: (String) -> Unit): Boolean {
    if (previous === this) return true
    if (previous.base !== base) return false
    if (recentKeys === previous.recentKeys) {
      for (i in recentValues.indices) if (recentValues[i] !== previous.recentValues[i]) action(recentKeys[i])
      return true
    }
    val prevLen = previous.recentKeys.size
    if (recentKeys.size >= prevLen && prevLen > 0 && recentKeys[prevLen - 1] === previous.recentKeys[prevLen - 1]) {
      var prefixMatches = true
      for (i in 0 until prevLen) {
        if (recentKeys[i] !== previous.recentKeys[i]) {
          prefixMatches = false
          break
        }
      }
      if (prefixMatches) {
        for (i in 0 until prevLen) if (recentValues[i] !== previous.recentValues[i]) action(recentKeys[i])
        for (i in prevLen until recentKeys.size) action(recentKeys[i])
        return true
      }
    }
    for (i in recentKeys.indices) {
      val id = recentKeys[i]
      val prevAt = previous.recentIndexOf(id)
      if (prevAt < 0 || recentValues[i] !== previous.recentValues[prevAt]) action(id)
    }
    for (id in previous.recentKeys) if (recentIndexOf(id) < 0) action(id)
    return true
  }

  fun toMap(): Map<String, V> {
    if (isEmpty) return emptyMap()
    val out = LinkedHashMap<String, V>(size * 4 / 3 + 1)
    forEachEntry { id, value -> out[id] = value }
    return out
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is RecordMap<*> || size != other.size) return false
    var same = true
    forEachEntry { id, value -> if (same && other[id] != value) same = false }
    return same
  }

  override fun hashCode(): Int {
    var sum = 0
    forEachEntry { id, value -> sum += id.hashCode() xor value.hashCode() }
    return sum
  }

  override fun toString(): String = toMap().toString()

  private fun recentIndexOf(id: String): Int {
    if (recentKeys.isEmpty()) return -1
    var slot = slotOf(id)
    while (true) {
      val at = (recentSlots[slot].toInt() and 0xFF) - 1
      if (at < 0) return -1
      if (recentKeys[at] == id) return at
      slot = (slot + 1) and SLOT_MASK
    }
  }

  private fun foldWith(extraId: String, extraValue: V): Base {
    val builder = Builder<V>(size + 1)
    forEachEntry { id, value -> builder.put(id, value) }
    builder.put(extraId, extraValue)
    return builder.buildBase()
  }

  private fun foldWithout(removedId: String): Base {
    val builder = Builder<V>(size - 1)
    forEachEntry { id, value -> if (id != removedId) builder.put(id, value) }
    return builder.buildBase()
  }

  internal class Builder<V : Any>(initialCapacity: Int = 16) {
    private var keys = arrayOfNulls<String>(maxOf(initialCapacity, 4))
    private var values = arrayOfNulls<Any>(keys.size)
    private var count = 0
    private var shortTable: ShortArray? = if (initialCapacity <= SHORT_INDEX_MAX) ShortArray(tableSizeFor(maxOf(initialCapacity, 4))) else null
    private var intTable: IntArray? = if (shortTable == null) IntArray(tableSizeFor(maxOf(initialCapacity, 4))) else null

    val size: Int
      get() = count

    @Suppress("UNCHECKED_CAST")
    operator fun get(id: String): V? {
      val at = indexOf(id)
      return if (at >= 0) values[at] as V else null
    }

    operator fun contains(id: String): Boolean = indexOf(id) >= 0

    fun put(id: String, value: V) {
      val sTable = shortTable
      if (sTable != null) {
        val mask = sTable.size - 1
        var slot = mix(id.hashCode()) and mask
        while (true) {
          val raw = sTable[slot].toInt() and 0xFFFF
          if (raw == 0) {
            if (count == SHORT_INDEX_MAX) {
              promoteToInt(sTable.size * 2)
              put(id, value)
              return
            }
            if (count == keys.size) growArrays()
            val at = count++
            keys[at] = id
            values[at] = value
            sTable[slot] = (at + 1).toShort()
            if (count * 4 >= sTable.size * 3) rehashShort(sTable.size * 2)
            return
          }
          val at = raw - 1
          if (keys[at] == id) {
            values[at] = value
            return
          }
          slot = (slot + 1) and mask
        }
      }
      val iTable = intTable!!
      val mask = iTable.size - 1
      var slot = mix(id.hashCode()) and mask
      while (true) {
        val raw = iTable[slot]
        if (raw == 0) {
          if (count == keys.size) growArrays()
          val at = count++
          keys[at] = id
          values[at] = value
          iTable[slot] = at + 1
          if (count * 4 >= iTable.size * 3) rehashInt(iTable.size * 2)
          return
        }
        val at = raw - 1
        if (keys[at] == id) {
          values[at] = value
          return
        }
        slot = (slot + 1) and mask
      }
    }

    private fun growArrays() {
      val nextCap = keys.size * 2
      keys = keys.copyOf(nextCap)
      values = values.copyOf(nextCap)
    }

    @Suppress("UNCHECKED_CAST")
    internal fun replaceValue(id: String, expected: V, replacement: V) {
      val at = indexOf(id)
      if (at >= 0 && values[at] === expected) values[at] = replacement
    }

    @Suppress("UNCHECKED_CAST")
    internal fun forEachMutable(transform: (String, V) -> V) {
      for (i in 0 until count) {
        val id = keys[i]!!
        val current = values[i] as V
        val next = transform(id, current)
        if (next !== current) values[i] = next
      }
    }

    private fun indexOf(id: String): Int {
      val sTable = shortTable
      if (sTable != null) {
        val mask = sTable.size - 1
        var slot = mix(id.hashCode()) and mask
        while (true) {
          val raw = sTable[slot].toInt() and 0xFFFF
          if (raw == 0) return -1
          val at = raw - 1
          if (keys[at] == id) return at
          slot = (slot + 1) and mask
        }
      }
      val iTable = intTable!!
      val mask = iTable.size - 1
      var slot = mix(id.hashCode()) and mask
      while (true) {
        val raw = iTable[slot]
        if (raw == 0) return -1
        val at = raw - 1
        if (keys[at] == id) return at
        slot = (slot + 1) and mask
      }
    }

    private fun rehashShort(newCap: Int) {
      val next = ShortArray(newCap)
      val mask = newCap - 1
      for (i in 0 until count) {
        var slot = mix(keys[i]!!.hashCode()) and mask
        while (next[slot].toInt() != 0) slot = (slot + 1) and mask
        next[slot] = (i + 1).toShort()
      }
      shortTable = next
    }

    private fun promoteToInt(newCap: Int) {
      shortTable = null
      rehashInt(newCap)
    }

    private fun rehashInt(newCap: Int) {
      val next = IntArray(newCap)
      val mask = newCap - 1
      for (i in 0 until count) {
        var slot = mix(keys[i]!!.hashCode()) and mask
        while (next[slot] != 0) slot = (slot + 1) and mask
        next[slot] = i + 1
      }
      intTable = next
    }

    @Suppress("UNCHECKED_CAST")
    internal fun buildBase(): Base {
      if (count == 0) return EMPTY_BASE
      val finalKeys = (if (count == keys.size) keys else keys.copyOf(count)) as Array<String>
      val finalValues = (if (count == values.size) values else values.copyOf(count)) as Array<Any>
      val cap = tableSizeFor(count)
      return if (count <= SHORT_INDEX_MAX) {
        val sTable = shortTable
        val slots =
          if (sTable != null && sTable.size == cap) sTable
          else
            ShortArray(cap).also { next ->
              val mask = cap - 1
              for (i in 0 until count) {
                var slot = mix(finalKeys[i].hashCode()) and mask
                while (next[slot].toInt() != 0) slot = (slot + 1) and mask
                next[slot] = (i + 1).toShort()
              }
            }
        Base(finalKeys, finalValues, slots, null)
      } else {
        val iTable = intTable
        val slots =
          if (iTable != null && iTable.size == cap) iTable
          else
            IntArray(cap).also { next ->
              val mask = cap - 1
              for (i in 0 until count) {
                var slot = mix(finalKeys[i].hashCode()) and mask
                while (next[slot] != 0) slot = (slot + 1) and mask
                next[slot] = i + 1
              }
            }
        Base(finalKeys, finalValues, null, slots)
      }
    }

    fun build(): RecordMap<V> = if (count == 0) empty() else RecordMap(buildBase(), NO_KEYS, NO_SLOTS, NO_VALUES, 0, count)
  }

  internal class Base(
    val keys: Array<String>,
    val values: Array<Any>,
    private val shortSlots: ShortArray?,
    private val intSlots: IntArray?,
  ) {
    val size: Int
      get() = keys.size

    fun indexOf(id: String): Int {
      if (keys.isEmpty()) return -1
      val sSlots = shortSlots
      if (sSlots != null) {
        val mask = sSlots.size - 1
        var slot = mix(id.hashCode()) and mask
        while (true) {
          val raw = sSlots[slot].toInt() and 0xFFFF
          if (raw == 0) return -1
          val at = raw - 1
          if (keys[at] == id) return at
          slot = (slot + 1) and mask
        }
      }
      val iSlots = intSlots!!
      val mask = iSlots.size - 1
      var slot = mix(id.hashCode()) and mask
      while (true) {
        val raw = iSlots[slot]
        if (raw == 0) return -1
        val at = raw - 1
        if (keys[at] == id) return at
        slot = (slot + 1) and mask
      }
    }

    fun get(id: String): Any? {
      val at = indexOf(id)
      return if (at >= 0) values[at] else null
    }
  }

  companion object {
    const val FOLD_NEW_AT = 32
    const val RECENT_CAP = 128
    private const val SLOT_COUNT = RECENT_CAP * 2
    private const val SLOT_MASK = SLOT_COUNT - 1
    private const val SHORT_INDEX_MAX = 65_534
    private const val NO_ENTRY: Byte = 0
    private val NO_KEYS = emptyArray<String>()
    private val NO_SLOTS = ByteArray(0)
    private val NO_VALUES = emptyArray<Any>()
    private val TOMBSTONE = Any()
    private val EMPTY_BASE = Base(NO_KEYS, NO_VALUES, null, null)
    private val EMPTY = RecordMap<Any>(EMPTY_BASE, NO_KEYS, NO_SLOTS, NO_VALUES, 0, 0)

    private fun mix(hash: Int): Int = hash xor (hash ushr 16)

    private fun slotOf(id: String): Int = mix(id.hashCode()) and SLOT_MASK

    private fun tableSizeFor(count: Int): Int {
      var cap = 4
      while (cap * 3 < count * 4) cap = cap shl 1
      return cap
    }

    @Suppress("UNCHECKED_CAST") fun <V : Any> empty(): RecordMap<V> = EMPTY as RecordMap<V>

    /** Takes ownership of [records]; the caller must not change it afterwards. */
    fun <V : Any> owning(records: Map<String, V>): RecordMap<V> {
      if (records.isEmpty()) return empty()
      val builder = Builder<V>(records.size)
      for ((id, value) in records) builder.put(id, value)
      return builder.build()
    }
  }
}
