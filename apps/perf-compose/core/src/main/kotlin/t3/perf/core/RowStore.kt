package t3.perf.core

/**
 * Per-row cache: one row per thread and one row per timeline item, plus a replay cursor per
 * subscription. The Android app implements it on SQLite; tests use [MemoryRowStore].
 * All writes come from the sync thread.
 */
interface RowStore {
  fun readThreads(): List<ThreadRow>
  fun readItems(threadId: String, lastN: Int = Int.MAX_VALUE): List<ItemRow>
  fun cursor(key: String): Long?

  /** Applies one batch of changes atomically (one transaction on SQLite). */
  fun write(batch: StoreBatch)
}

class StoreBatch {
  var replaceThreads: List<ThreadRow>? = null
  val upsertThreads = LinkedHashMap<String, ThreadRow>()
  val deleteThreads = LinkedHashSet<String>()
  /** threadId to the full replacement timeline. */
  val replaceItems = LinkedHashMap<String, List<ItemRow>>()
  val upsertItems = LinkedHashMap<Pair<String, String>, ItemRow>()
  val cursors = LinkedHashMap<String, Long>()
  val isEmpty: Boolean
    get() = replaceThreads == null && upsertThreads.isEmpty() && deleteThreads.isEmpty() &&
      replaceItems.isEmpty() && upsertItems.isEmpty() && cursors.isEmpty()
}

object CursorKeys {
  const val SHELL = "shell"
  fun thread(threadId: String) = "thread:$threadId"
}

class MemoryRowStore : RowStore {
  private val threads = LinkedHashMap<String, ThreadRow>()
  private val items = HashMap<String, LinkedHashMap<String, ItemRow>>()
  private val cursors = HashMap<String, Long>()

  @Synchronized override fun readThreads() = threads.values.sortedByDescending { it.updatedAt }
  @Synchronized override fun readItems(threadId: String, lastN: Int) =
    items[threadId]?.values?.sortedBy { it.position }?.takeLast(lastN) ?: emptyList()
  @Synchronized override fun cursor(key: String) = cursors[key]

  @Synchronized override fun write(batch: StoreBatch) {
    batch.replaceThreads?.let { rows -> threads.clear(); rows.forEach { threads[it.id] = it } }
    batch.deleteThreads.forEach { threads.remove(it) }
    batch.upsertThreads.values.forEach { threads[it.id] = it }
    batch.replaceItems.forEach { (threadId, rows) ->
      items[threadId] = LinkedHashMap<String, ItemRow>().also { m -> rows.forEach { m[it.id] = it } }
    }
    batch.upsertItems.values.forEach { items.getOrPut(it.threadId) { LinkedHashMap() }[it.id] = it }
    cursors.putAll(batch.cursors)
  }
}
