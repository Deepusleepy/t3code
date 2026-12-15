package dev.deepu.fast.core.domain

/**
 * An immutable id-keyed map in first-insertion order.
 */
class RecordMap<V : Any> private constructor(
  private val base: Map<String, V>,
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
    return if (at >= 0) recentValues[at] as V else base[id]
  }

  operator fun contains(id: String): Boolean = get(id) != null

  fun put(id: String, value: V): RecordMap<V> {
    val at = recentIndexOf(id)
    if (at >= 0) {
      val values = recentValues.copyOf()
      values[at] = value
      return RecordMap(base, recentKeys, recentSlots, values, recentInBase, size)
    }
    val inBase = base.containsKey(id)
    val count = recentKeys.size
    if (count >= RECENT_CAP || (!inBase && count >= FOLD_NEW_AT)) {
      val folded = merged(size + 1)
      folded[id] = value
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
    if (get(id) == null) return this
    if (size == 1) return empty()
    val folded = merged(size)
    folded.remove(id)
    return RecordMap(folded, NO_KEYS, NO_SLOTS, NO_VALUES, 0, folded.size)
  }

  @Suppress("UNCHECKED_CAST")
  fun removeAll(ids: Set<String>): RecordMap<V> {
    if (ids.isEmpty() || isEmpty) return this
    var present = 0
    for (id in ids) if (get(id) != null) present++
    if (present == 0) return this
    if (present == size) return empty()
    val folded = LinkedHashMap<String, V>((size - present) * 4 / 3 + 1)
    if (recentInBase == 0) {
      for ((id, value) in base) if (id !in ids) folded[id] = value
    } else {
      for ((id, value) in base) {
        if (id !in ids) {
          val at = recentIndexOf(id)
          folded[id] = if (at >= 0) recentValues[at] as V else value
        }
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) {
        val id = recentKeys[at]
        if (id !in ids && !base.containsKey(id)) folded[id] = recentValues[at] as V
      }
    }
    return owning(folded)
  }

  @Suppress("UNCHECKED_CAST")
  fun forEach(action: (V) -> Unit) {
    if (recentInBase == 0) {
      for (value in base.values) action(value)
    } else {
      for ((id, value) in base) {
        val at = recentIndexOf(id)
        action(if (at >= 0) recentValues[at] as V else value)
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) if (!base.containsKey(recentKeys[at])) action(recentValues[at] as V)
    }
  }

  @Suppress("UNCHECKED_CAST")
  fun any(predicate: (V) -> Boolean): Boolean {
    if (recentInBase == 0) {
      for (value in base.values) if (predicate(value)) return true
    } else {
      for ((id, value) in base) {
        val at = recentIndexOf(id)
        if (predicate(if (at >= 0) recentValues[at] as V else value)) return true
      }
    }
    if (recentKeys.size > recentInBase) {
      for (at in recentKeys.indices) if (!base.containsKey(recentKeys[at]) && predicate(recentValues[at] as V)) return true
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
    for (id in recentKeys) action(id)
    for (id in previous.recentKeys) if (recentIndexOf(id) < 0) action(id)
    return true
  }

  fun toMap(): Map<String, V> = if (recentKeys.isEmpty()) base else merged(size)

  override fun equals(other: Any?): Boolean = this === other || (other is RecordMap<*> && size == other.size && toMap() == other.toMap())

  override fun hashCode(): Int = toMap().hashCode()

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

  @Suppress("UNCHECKED_CAST")
  private fun merged(capacity: Int): LinkedHashMap<String, V> {
    val merged = LinkedHashMap<String, V>(capacity * 4 / 3 + 1)
    merged.putAll(base)
    for (at in recentKeys.indices) merged[recentKeys[at]] = recentValues[at] as V
    return merged
  }

  companion object {
    const val FOLD_NEW_AT = 32
    const val RECENT_CAP = 128
    private const val SLOT_COUNT = RECENT_CAP * 2
    private const val SLOT_MASK = SLOT_COUNT - 1
    private const val NO_ENTRY: Byte = 0
    private val NO_KEYS = emptyArray<String>()
    private val NO_SLOTS = ByteArray(0)
    private val NO_VALUES = emptyArray<Any>()
    private val EMPTY = RecordMap<Any>(emptyMap(), NO_KEYS, NO_SLOTS, NO_VALUES, 0, 0)

    private fun slotOf(id: String): Int {
      val hash = id.hashCode()
      return (hash xor (hash ushr 16)) and SLOT_MASK
    }

    @Suppress("UNCHECKED_CAST") fun <V : Any> empty(): RecordMap<V> = EMPTY as RecordMap<V>

    /** Takes ownership of [records]; the caller must not change it afterwards. */
    fun <V : Any> owning(records: Map<String, V>): RecordMap<V> = if (records.isEmpty()) empty() else RecordMap(records, NO_KEYS, NO_SLOTS, NO_VALUES, 0, records.size)
  }
}
