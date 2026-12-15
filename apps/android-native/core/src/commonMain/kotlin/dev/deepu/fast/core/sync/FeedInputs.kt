package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.feed.FeedInput
import dev.deepu.fast.core.feed.MessageInfo
import dev.deepu.fast.core.feed.RunInfo
import dev.deepu.fast.core.feed.RuntimeRequestInfo
import dev.deepu.fast.core.feed.VisibleItem
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject

/**
 * Builds [FeedInput] from a projection. Typed maps mirror the projection's record lists through
 * their mutation journals, so a batch costs only what it touched. The maps and the visible list
 * are live views: valid for one derive call, which must not keep them.
 */
class FeedInputBuilder {
  private var source: ThreadProjection? = null
  private var visible: List<VisibleItem> = emptyList()
  private val runs = LinkedHashMap<RunId, RunInfo>()
  private val messages = LinkedHashMap<MessageId, MessageInfo>()
  private val requests = LinkedHashMap<RuntimeRequestId, RuntimeRequestInfo>()
  private val subagents = LinkedHashMap<String, JsonObject>()
  private val requestItems = LinkedHashMap<String, JsonObject>()

  fun build(projection: ThreadProjection): FeedInput {
    if (source !== projection) rebuild(projection) else catchUp(projection)
    return FeedInput(
      threadId = ThreadId(projection.threadId),
      visible = visible,
      runs = runs,
      messages = messages,
      runtimeRequests = requests,
      subagents = subagents,
      hasOlderHistory = projection.hasMoreHistory,
      retainedRequests = retained(projection),
    )
  }

  private fun rebuild(projection: ThreadProjection) {
    source = projection
    visible = VisibleView(projection.visible)
    runs.clear()
    messages.clear()
    requests.clear()
    subagents.clear()
    requestItems.clear()
    for (record in projection.runs.values) runs[RunId(record.requireString("id"))] = runInfo(record)
    for (record in projection.messages.values) messages[MessageId(record.requireString("id"))] = messageInfo(record)
    for (record in projection[Collection.RuntimeRequests].values) requests[RuntimeRequestId(record.requireString("id"))] = requestInfo(record)
    for (record in projection[Collection.Subagents].values) subagents[record.requireString("id")] = record
    for (record in projection.turnItems.values) trackRequestItem(record.requireString("id"), record)
    for (list in projection.records.values) list.drainJournal {}
  }

  private fun catchUp(projection: ThreadProjection) {
    mirror(projection.runs, runs, ::RunId, ::runInfo)
    mirror(projection.messages, messages, ::MessageId, ::messageInfo)
    mirror(projection[Collection.RuntimeRequests], requests, ::RuntimeRequestId, ::requestInfo)
    mirror(projection[Collection.Subagents], subagents, { it }, { it })
    val items = projection.turnItems
    items.drainJournal { change ->
      val record = if (change.removed) null else items[change.id]
      requestItems.remove(change.id)
      if (record != null) trackRequestItem(change.id, record)
    }
    for ((collection, list) in projection.records) {
      if (collection !in mirrored) list.drainJournal {}
    }
  }

  private inline fun <K, V> mirror(list: RecordList, out: LinkedHashMap<K, V>, key: (String) -> K, parse: (JsonObject) -> V) {
    list.drainJournal { change ->
      val record = if (change.removed) null else list[change.id]
      if (record == null) out.remove(key(change.id)) else out[key(change.id)] = parse(record)
    }
  }

  private fun trackRequestItem(id: String, record: JsonObject) {
    val type = record.string("type")
    if (type == "approval_request" || type == "user_input_request") requestItems[id] = record
  }

  private fun retained(projection: ThreadProjection): List<VisibleItem> {
    if (requestItems.isEmpty()) return emptyList()
    var out: ArrayList<JsonObject>? = null
    for (item in requestItems.values) {
      val requestId = item.string("requestId") ?: continue
      if (requests[RuntimeRequestId(requestId)]?.status != "pending") continue
      val id = item.requireString("id")
      if (projection.visible.any { it.isLocal && it.sourceItemId == id }) continue
      (out ?: ArrayList<JsonObject>().also { out = it }).add(item)
    }
    val found = out ?: return emptyList()
    found.sortBy { it.long("ordinal") ?: 0L }
    val threadId = ThreadId(projection.threadId)
    return found.map { VisibleItem(threadId, ItemId(it.requireString("id")), "local", it) }
  }

  private class VisibleView(private val rows: List<VisibleRow>) : AbstractList<VisibleItem>() {
    override val size: Int
      get() = rows.size

    override fun get(index: Int): VisibleItem = rows[index].feedItem
  }

  private fun runInfo(run: JsonObject) =
    RunInfo(
      id = RunId(run.requireString("id")),
      ordinal = run.long("ordinal") ?: 0L,
      status = run.string("status").orEmpty(),
      userMessageId = run.string("userMessageId")?.let(::MessageId),
      providerInstanceId = run.string("providerInstanceId"),
      requestedAtEpochMs = Timestamps.parseMs(run.string("requestedAt")),
      startedAtEpochMs = Timestamps.parseMs(run.string("startedAt")),
      completedAtEpochMs = Timestamps.parseMs(run.string("completedAt")),
    )

  private fun messageInfo(message: JsonObject) =
    MessageInfo(
      id = MessageId(message.requireString("id")),
      runId = message.string("runId")?.let(::RunId),
      role = message.string("role").orEmpty(),
      text = message.string("text").orEmpty(),
      streaming = message.bool("streaming") == true,
      createdAtEpochMs = Timestamps.parseMs(message.string("createdAt")),
      updatedAtEpochMs = Timestamps.parseMs(message.string("updatedAt")),
      attachments = message.array("attachments").orEmpty().mapNotNull { it as? JsonObject },
    )

  private fun requestInfo(request: JsonObject) =
    RuntimeRequestInfo(
      id = RuntimeRequestId(request.requireString("id")),
      kind = request.string("kind").orEmpty(),
      status = request.string("status").orEmpty(),
      responseCapability = request.obj("responseCapability"),
      createdAtEpochMs = Timestamps.parseMs(request.string("createdAt")),
    )

  private companion object {
    val mirrored = setOf(Collection.Runs, Collection.Messages, Collection.RuntimeRequests, Collection.Subagents, Collection.TurnItems)
  }
}
