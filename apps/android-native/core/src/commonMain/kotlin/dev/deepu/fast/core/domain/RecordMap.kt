package dev.deepu.fast.core.domain

/**
 * An immutable id-keyed map in first-insertion order backed by a snapshot base, a persistent
 * 16-way HAMT overlay and a single hot-key slot so repeated updates to one streaming record
 * allocate only the wrapper and multi-id updates never fold the whole map.
 */
class RecordMap<V : Any> private constructor(
  private val base: Map<String, V>,
  private val overlay: Node?,
  private val hotKey: String?,
  private val hotValue: V?,
  private val hotOrder: Int,
  val size: Int,
  private val nextOrder: Int,
) {
  val isEmpty: Boolean
    get() = size == 0

  @Suppress("UNCHECKED_CAST")
  operator fun get(id: String): V? {
    if (id == hotKey) return hotValue
    val over = overlay?.get(id, id.hashCode(), 0)
    if (over != null) return unwrap(over) as V?
    return base[id]
  }

  operator fun contains(id: String): Boolean = get(id) != null

  fun put(id: String, value: V): RecordMap<V> {
    if (id == hotKey) return RecordMap(base, overlay, id, value, hotOrder, size, nextOrder)
    val flushed =
      if (hotKey != null) {
        val entry: Any = if (hotOrder == IN_BASE) hotValue!! else Added(hotValue!!, hotOrder)
        (overlay ?: Node.EMPTY).put(hotKey, hotKey.hashCode(), 0, entry)
      } else overlay
    val prevOver = flushed?.get(id, id.hashCode(), 0)
    val inBase = base.containsKey(id)
    val existed = if (prevOver != null) prevOver !== Removed else inBase
    val order: Int
    val next: Int
    if (inBase && prevOver !== Removed && prevOver !is Added) {
      order = IN_BASE
      next = nextOrder
    } else if (prevOver is Added) {
      order = prevOver.order
      next = nextOrder
    } else {
      order = nextOrder
      next = nextOrder + 1
    }
    return RecordMap(base, flushed, id, value, order, size + if (existed) 0 else 1, next)
  }

  fun remove(id: String): RecordMap<V> {
    if (get(id) == null) return this
    var nextOverlay = overlay
    var nextHotKey = hotKey
    var nextHotValue = hotValue
    var nextHotOrder = hotOrder
    if (id == hotKey) {
      nextHotKey = null
      nextHotValue = null
      nextHotOrder = IN_BASE
    }
    nextOverlay =
      if (base.containsKey(id)) (nextOverlay ?: Node.EMPTY).put(id, id.hashCode(), 0, Removed)
      else nextOverlay?.remove(id, id.hashCode(), 0)
    return RecordMap(base, nextOverlay, nextHotKey, nextHotValue, nextHotOrder, size - 1, nextOrder)
  }

  @Suppress("UNCHECKED_CAST")
  fun forEach(action: (V) -> Unit) {
    for ((id, value) in base) {
      if (id == hotKey) {
        if (hotOrder == IN_BASE) action(hotValue!!)
        continue
      }
      val over = overlay?.get(id, id.hashCode(), 0)
      when {
        over == null -> action(value)
        over === Removed || over is Added -> Unit
        else -> action(over as V)
      }
    }
    if (nextOrder == 0) return
    if (overlay == null) {
      if (hotKey != null && hotOrder != IN_BASE) action(hotValue!!)
      return
    }
    val added = collectAdded()
    for (i in added.indices) action(added[i].value as V)
  }

  @Suppress("UNCHECKED_CAST")
  fun any(predicate: (V) -> Boolean): Boolean {
    if (hotKey != null && predicate(hotValue!!)) return true
    val over = overlay
    if (over != null && over.anyEntry { key, entry -> key != hotKey && entry !== Removed && predicate(unwrap(entry) as V) }) return true
    for ((id, value) in base) {
      if (id == hotKey) continue
      if (over?.get(id, id.hashCode(), 0) != null) continue
      if (predicate(value)) return true
    }
    return false
  }

  @Suppress("UNCHECKED_CAST")
  fun toMap(): Map<String, V> {
    if (overlay == null && hotKey == null) return base
    val merged = LinkedHashMap<String, V>(size * 4 / 3 + 1)
    for ((id, value) in base) {
      if (id == hotKey) {
        if (hotOrder == IN_BASE) merged[id] = hotValue!!
        continue
      }
      val over = overlay?.get(id, id.hashCode(), 0)
      when {
        over == null -> merged[id] = value
        over === Removed || over is Added -> Unit
        else -> merged[id] = over as V
      }
    }
    if (nextOrder > 0) {
      if (overlay == null) {
        if (hotKey != null && hotOrder != IN_BASE) merged[hotKey] = hotValue!!
      } else {
        val added = collectAdded()
        for (i in added.indices) {
          val item = added[i]
          merged[item.key] = item.value as V
        }
      }
    }
    return merged
  }

  private fun collectAdded(): ArrayList<OrderedEntry> {
    val out = ArrayList<OrderedEntry>()
    overlay?.forEachEntry { key, entry ->
      if (key != hotKey && entry is Added) out.add(OrderedEntry(key, entry.value, entry.order))
    }
    if (hotKey != null && hotOrder != IN_BASE) out.add(OrderedEntry(hotKey, hotValue!!, hotOrder))
    out.sortBy { it.order }
    return out
  }

  override fun equals(other: Any?): Boolean = this === other || (other is RecordMap<*> && size == other.size && toMap() == other.toMap())

  override fun hashCode(): Int = toMap().hashCode()

  override fun toString(): String = toMap().toString()

  private data object Removed

  private class Added(val value: Any, val order: Int)

  private class OrderedEntry(val key: String, val value: Any, val order: Int)

  private class Collision(val hash: Int, val keys: Array<String>, val values: Array<Any>) {
    fun get(key: String): Any? {
      for (i in keys.indices) if (keys[i] == key) return values[i]
      return null
    }

    fun put(key: String, value: Any): Collision {
      for (i in keys.indices) {
        if (keys[i] == key) {
          if (values[i] === value) return this
          val nextValues = values.copyOf()
          nextValues[i] = value
          return Collision(hash, keys, nextValues)
        }
      }
      val nextKeys = Array(keys.size + 1) { if (it < keys.size) keys[it] else key }
      val nextValues = Array(values.size + 1) { if (it < values.size) values[it] else value }
      return Collision(hash, nextKeys, nextValues)
    }

    fun remove(key: String): Collision? {
      val at = keys.indexOf(key)
      if (at < 0) return this
      if (keys.size == 1) return null
      val nextKeys = Array(keys.size - 1) { if (it < at) keys[it] else keys[it + 1] }
      val nextValues = Array(values.size - 1) { if (it < at) values[it] else values[it + 1] }
      return Collision(hash, nextKeys, nextValues)
    }

    inline fun forEachEntry(action: (String, Any) -> Unit) {
      for (i in keys.indices) action(keys[i], values[i])
    }

    inline fun anyEntry(predicate: (String, Any) -> Boolean): Boolean {
      for (i in keys.indices) if (predicate(keys[i], values[i])) return true
      return false
    }
  }

  private class Node(val dataMap: Int, val nodeMap: Int, val content: Array<Any?>) {
    fun get(key: String, hash: Int, shift: Int): Any? {
      val bit = 1 shl ((hash ushr shift) and MASK)
      if (dataMap and bit != 0) {
        val idx = (dataMap and (bit - 1)).countOneBits() shl 1
        return if (content[idx] == key) content[idx + 1] else null
      }
      if (nodeMap and bit != 0) {
        val idx = content.size - 1 - (nodeMap and (bit - 1)).countOneBits()
        return when (val child = content[idx]) {
          is Node -> child.get(key, hash, shift + SHIFT)
          is Collision -> child.get(key)
          else -> null
        }
      }
      return null
    }

    fun put(key: String, hash: Int, shift: Int, value: Any): Node {
      val bit = 1 shl ((hash ushr shift) and MASK)
      if (dataMap and bit != 0) {
        val idx = (dataMap and (bit - 1)).countOneBits() shl 1
        val existingKey = content[idx] as String
        if (existingKey == key) {
          if (content[idx + 1] === value) return this
          val next = content.copyOf()
          next[idx + 1] = value
          return Node(dataMap, nodeMap, next)
        }
        val child = mergeTwo(existingKey, existingKey.hashCode(), content[idx + 1]!!, key, hash, value, shift + SHIFT)
        val rank = (nodeMap and (bit - 1)).countOneBits()
        val len = content.size
        val split = len - rank
        val next = arrayOfNulls<Any?>(len - 1)
        content.copyInto(next, 0, 0, idx)
        content.copyInto(next, idx, idx + 2, split)
        next[len - 2 - rank] = child
        content.copyInto(next, len - 1 - rank, split, len)
        return Node(dataMap xor bit, nodeMap or bit, next)
      }
      if (nodeMap and bit != 0) {
        val idx = content.size - 1 - (nodeMap and (bit - 1)).countOneBits()
        val oldChild = content[idx]
        val newChild: Any =
          if (oldChild is Node) oldChild.put(key, hash, shift + SHIFT, value)
          else (oldChild as Collision).put(key, value)
        if (newChild === oldChild) return this
        val next = content.copyOf()
        next[idx] = newChild
        return Node(dataMap, nodeMap, next)
      }
      val idx = (dataMap and (bit - 1)).countOneBits() shl 1
      val next = arrayOfNulls<Any?>(content.size + 2)
      content.copyInto(next, 0, 0, idx)
      next[idx] = key
      next[idx + 1] = value
      content.copyInto(next, idx + 2, idx, content.size)
      return Node(dataMap or bit, nodeMap, next)
    }

    fun remove(key: String, hash: Int, shift: Int): Node? {
      val bit = 1 shl ((hash ushr shift) and MASK)
      if (dataMap and bit != 0) {
        val idx = (dataMap and (bit - 1)).countOneBits() shl 1
        if (content[idx] != key) return this
        if (content.size == 2) return null
        val next = arrayOfNulls<Any?>(content.size - 2)
        content.copyInto(next, 0, 0, idx)
        content.copyInto(next, idx, idx + 2, content.size)
        return Node(dataMap xor bit, nodeMap, next)
      }
      if (nodeMap and bit != 0) {
        val idx = content.size - 1 - (nodeMap and (bit - 1)).countOneBits()
        val oldChild = content[idx]
        val newChild: Any? =
          if (oldChild is Node) oldChild.remove(key, hash, shift + SHIFT)
          else (oldChild as Collision).remove(key)
        if (newChild === oldChild) return this
        if (newChild == null) {
          if (content.size == 1) return null
          val next = arrayOfNulls<Any?>(content.size - 1)
          content.copyInto(next, 0, 0, idx)
          content.copyInto(next, idx, idx + 1, content.size)
          return Node(dataMap, nodeMap xor bit, next)
        }
        val next = content.copyOf()
        next[idx] = newChild
        return Node(dataMap, nodeMap, next)
      }
      return this
    }

    fun forEachEntry(action: (String, Any) -> Unit) {
      val dataEnd = dataMap.countOneBits() shl 1
      var i = 0
      while (i < dataEnd) {
        action(content[i] as String, content[i + 1]!!)
        i += 2
      }
      while (i < content.size) {
        when (val child = content[i]) {
          is Node -> child.forEachEntry(action)
          is Collision -> child.forEachEntry(action)
        }
        i++
      }
    }

    fun anyEntry(predicate: (String, Any) -> Boolean): Boolean {
      val dataEnd = dataMap.countOneBits() shl 1
      var i = 0
      while (i < dataEnd) {
        if (predicate(content[i] as String, content[i + 1]!!)) return true
        i += 2
      }
      while (i < content.size) {
        val matched =
          when (val child = content[i]) {
            is Node -> child.anyEntry(predicate)
            is Collision -> child.anyEntry(predicate)
            else -> false
          }
        if (matched) return true
        i++
      }
      return false
    }

    companion object {
      val EMPTY = Node(0, 0, emptyArray())

      fun mergeTwo(k1: String, h1: Int, v1: Any, k2: String, h2: Int, v2: Any, shift: Int): Any {
        if (shift >= 32) return Collision(h1, arrayOf(k1, k2), arrayOf(v1, v2))
        val b1 = (h1 ushr shift) and MASK
        val b2 = (h2 ushr shift) and MASK
        if (b1 != b2) {
          val entries = if (b1 < b2) arrayOf<Any?>(k1, v1, k2, v2) else arrayOf<Any?>(k2, v2, k1, v1)
          return Node((1 shl b1) or (1 shl b2), 0, entries)
        }
        return Node(0, 1 shl b1, arrayOf(mergeTwo(k1, h1, v1, k2, h2, v2, shift + SHIFT)))
      }
    }
  }

  companion object {
    private const val IN_BASE = -1
    private const val SHIFT = 4
    private const val MASK = 0xF
    private val EMPTY = RecordMap<Any>(emptyMap(), null, null, null, IN_BASE, 0, 0)

    private fun unwrap(entry: Any): Any? =
      when (entry) {
        Removed -> null
        is Added -> entry.value
        else -> entry
      }

    @Suppress("UNCHECKED_CAST") fun <V : Any> empty(): RecordMap<V> = EMPTY as RecordMap<V>

    /** Takes ownership of [records]; the caller must not change it afterwards. */
    fun <V : Any> owning(records: Map<String, V>): RecordMap<V> =
      if (records.isEmpty()) empty() else RecordMap(records, null, null, null, IN_BASE, records.size, 0)
  }
}
