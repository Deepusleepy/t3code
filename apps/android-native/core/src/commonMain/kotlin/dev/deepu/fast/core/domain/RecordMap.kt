package dev.deepu.fast.core.domain

/**
 * An immutable id-keyed map in first-insertion order whose single-record update copies a small
 * recent layer instead of the whole map. The layer folds into the base once it holds [FOLD_AT] ids.
 */
class RecordMap<V : Any> private constructor(private val base: Map<String, V>, private val recent: Map<String, V>, val size: Int) {
  val isEmpty: Boolean
    get() = size == 0

  operator fun get(id: String): V? = recent[id] ?: base[id]

  operator fun contains(id: String): Boolean = get(id) != null

  fun put(id: String, value: V): RecordMap<V> {
    val added = if (recent.containsKey(id) || base.containsKey(id)) 0 else 1
    if (recent.size >= FOLD_AT && !recent.containsKey(id)) {
      val folded = LinkedHashMap<String, V>((size + 1) * 4 / 3 + 1)
      folded.putAll(base)
      folded.putAll(recent)
      folded[id] = value
      return RecordMap(folded, emptyMap(), size + added)
    }
    val layer = LinkedHashMap<String, V>(recent.size + 2)
    layer.putAll(recent)
    layer[id] = value
    return RecordMap(base, layer, size + added)
  }

  fun remove(id: String): RecordMap<V> {
    if (get(id) == null) return this
    val folded = LinkedHashMap<String, V>(size * 4 / 3 + 1)
    folded.putAll(base)
    folded.putAll(recent)
    folded.remove(id)
    return RecordMap(folded, emptyMap(), size - 1)
  }

  fun forEach(action: (V) -> Unit) {
    for ((id, value) in base) action(recent[id] ?: value)
    for ((id, value) in recent) if (!base.containsKey(id)) action(value)
  }

  fun any(predicate: (V) -> Boolean): Boolean {
    for ((id, value) in base) if (predicate(recent[id] ?: value)) return true
    for ((id, value) in recent) if (!base.containsKey(id) && predicate(value)) return true
    return false
  }

  fun toMap(): Map<String, V> {
    if (recent.isEmpty()) return base
    val merged = LinkedHashMap<String, V>(size * 4 / 3 + 1)
    merged.putAll(base)
    merged.putAll(recent)
    return merged
  }

  override fun equals(other: Any?): Boolean = other is RecordMap<*> && toMap() == other.toMap()

  override fun hashCode(): Int = toMap().hashCode()

  override fun toString(): String = toMap().toString()

  companion object {
    const val FOLD_AT = 32
    private val EMPTY = RecordMap<Any>(emptyMap(), emptyMap(), 0)

    @Suppress("UNCHECKED_CAST") fun <V : Any> empty(): RecordMap<V> = EMPTY as RecordMap<V>

    /** Takes ownership of [records]; the caller must not change it afterwards. */
    fun <V : Any> owning(records: Map<String, V>): RecordMap<V> = if (records.isEmpty()) empty() else RecordMap(records, emptyMap(), records.size)
  }
}
