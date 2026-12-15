package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.feed.VisibleItem
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject

enum class Collection(val code: Int, val wireKey: String) {
  Runs(1, "runs"),
  Attempts(2, "attempts"),
  Nodes(3, "nodes"),
  Subagents(4, "subagents"),
  ProviderSessions(5, "providerSessions"),
  ProviderThreads(6, "providerThreads"),
  ProviderTurns(7, "providerTurns"),
  RuntimeRequests(8, "runtimeRequests"),
  Messages(9, "messages"),
  Plans(10, "plans"),
  TurnItems(11, "turnItems"),
  CheckpointScopes(12, "checkpointScopes"),
  Checkpoints(13, "checkpoints"),
  ContextHandoffs(14, "contextHandoffs"),
  ContextTransfers(15, "contextTransfers");

  companion object {
    private val byCode = entries.associateBy { it.code }

    fun of(code: Int): Collection = byCode.getValue(code)
  }
}

/** Records keyed by id in first-insertion order, the way the reference upserts them. */
class RecordList {
  private val records = LinkedHashMap<String, JsonObject>()
  private val ordinals = HashMap<String, Long>()
  private var nextOrdinal = 0L
  val dirty = HashSet<String>()
  val removed = HashSet<String>()
  private val journal = ArrayList<Change>()

  /** One mutation in order, so a consumer can mirror this list's contents and insertion order. */
  class Change(val id: String, val removed: Boolean)

  val size: Int
    get() = records.size

  val values: kotlin.collections.Collection<JsonObject>
    get() = records.values

  operator fun get(id: String): JsonObject? = records[id]

  fun ordinalOf(id: String): Long = ordinals.getValue(id)

  fun upsert(record: JsonObject) {
    val id = record.requireString("id")
    put(id, record)
  }

  fun put(id: String, record: JsonObject) {
    if (records.put(id, record) == null) ordinals[id] = nextOrdinal++
    dirty.add(id)
    removed.remove(id)
    journal.add(Change(id, removed = false))
  }

  fun restore(id: String, ordinal: Long, record: JsonObject) {
    records[id] = record
    ordinals[id] = ordinal
    if (ordinal >= nextOrdinal) nextOrdinal = ordinal + 1
    journal.add(Change(id, removed = false))
  }

  fun remove(id: String) {
    if (records.remove(id) != null) {
      ordinals.remove(id)
      dirty.remove(id)
      removed.add(id)
      journal.add(Change(id, removed = true))
    }
  }

  /** Hands every mutation since the last drain to [consumer], oldest first. One consumer per list. */
  inline fun drainJournal(consumer: (Change) -> Unit) {
    val changes = takeJournal() ?: return
    for (change in changes) consumer(change)
  }

  @PublishedApi
  internal fun takeJournal(): List<Change>? {
    if (journal.isEmpty()) return null
    val changes = ArrayList(journal)
    journal.clear()
    return changes
  }

  fun clearChanges() {
    dirty.clear()
    removed.clear()
  }
}

/** One transcript row. Local rows share their item object with `turnItems`. */
class VisibleRow(val visibility: String, val sourceThreadId: String, val sourceItemId: String, val item: JsonObject) {
  val ordinal: Long = item.long("ordinal") ?: 0L
  val runId: String? = item.string("runId")
  val isLocal: Boolean
    get() = visibility == "local"

  val feedItem: VisibleItem by lazy(LazyThreadSafetyMode.NONE) {
    VisibleItem(ThreadId(sourceThreadId), ItemId(sourceItemId), visibility, item)
  }

  fun withItem(next: JsonObject) = VisibleRow(visibility, sourceThreadId, sourceItemId, next)
}

/**
 * The reduced detail projection of one thread. Mutated only on the environment's writer. Dirty
 * tracking lets persistence write just what a batch touched.
 */
class ThreadProjection(var thread: JsonObject, var updatedAt: String) {
  val records: Map<Collection, RecordList> = Collection.entries.associateWith { RecordList() }
  val visible = ArrayList<VisibleRow>()
  private var visibleByItemId: HashMap<String, Int>? = null
  var hasInterruptResult: Boolean = false
  var historyCursor: String? = null
  var hasMoreHistory: Boolean = false
  var latestLocalTurnOrdinal: Long? = null
  var partialTimeline: Boolean = false
  var metaDirty = true
  var visibleDirty = true

  val threadId: String
    get() = thread.requireString("id")

  operator fun get(collection: Collection): RecordList = records.getValue(collection)

  val runs: RecordList
    get() = get(Collection.Runs)

  val turnItems: RecordList
    get() = get(Collection.TurnItems)

  val messages: RecordList
    get() = get(Collection.Messages)

  fun visibleIndexOf(sourceItemId: String): Int {
    val map = visibleByItemId ?: rebuildVisibleIndex()
    return map[sourceItemId] ?: -1
  }

  fun hasVisibleItem(sourceItemId: String): Boolean = visibleIndexOf(sourceItemId) >= 0

  fun appendVisible(row: VisibleRow) {
    val idx = visible.size
    visible.add(row)
    visibleByItemId?.put(row.sourceItemId, idx)
    if (row.item.string("type") == "run_interrupt_result") hasInterruptResult = true
  }

  fun invalidateVisibleIndex() {
    visibleByItemId = null
  }

  private fun rebuildVisibleIndex(): HashMap<String, Int> {
    val map = HashMap<String, Int>((visible.size * 2).coerceAtLeast(16))
    for (i in visible.indices) {
      val row = visible[i]
      map[row.sourceItemId] = i
      if (row.item.string("type") == "run_interrupt_result") hasInterruptResult = true
    }
    visibleByItemId = map
    return map
  }

  fun hasActiveSubagent(): Boolean {
    for (sub in get(Collection.Subagents).values) {
      val status = sub.string("status")
      if (status == "running" || status == "starting" || status == "pending" || status == "waiting" || status == "queued") return true
    }
    for (item in turnItems.values) {
      if (item.string("type") != "subagent") continue
      val status = item.string("status")
      if (status == "running" || status == "pending" || status == "waiting") return true
    }
    return false
  }

  fun hasPendingQuestionWithoutCard(): Boolean {
    val pendingQuestions = ArrayList<String>()
    for (req in get(Collection.RuntimeRequests).values) {
      if (req.string("kind") == "user_input" && req.string("status") == "pending") {
        req.string("id")?.let(pendingQuestions::add)
      }
    }
    if (pendingQuestions.isEmpty()) return false
    val present = HashSet<String>()
    for (item in turnItems.values) {
      if (item.string("type") == "user_input_request") item.string("requestId")?.let(present::add)
    }
    return pendingQuestions.any { it !in present }
  }

  fun clearChanges() {
    for (list in records.values) list.clearChanges()
    metaDirty = false
    visibleDirty = false
  }
}
