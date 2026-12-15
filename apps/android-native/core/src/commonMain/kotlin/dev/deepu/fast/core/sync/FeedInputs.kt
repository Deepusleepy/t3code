package dev.deepu.fast.core.sync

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
 * Builds [FeedInput] from a projection. Typed views are cached per record instance, so a batch
 * that touched one message re-parses only that message.
 */
class FeedInputBuilder {
  private class Cached<V>(val source: JsonObject, val value: V)

  private val runs = HashMap<String, Cached<RunInfo>>()
  private val messages = HashMap<String, Cached<MessageInfo>>()
  private val requests = HashMap<String, Cached<RuntimeRequestInfo>>()

  fun build(projection: ThreadProjection): FeedInput {
    val visible = ArrayList<VisibleItem>(projection.visible.size)
    for (row in projection.visible) visible.add(row.feedItem)
    return FeedInput(
      threadId = ThreadId(projection.threadId),
      visible = visible,
      runs = view(projection.runs, runs, ::runInfo).mapKeysTo(LinkedHashMap()) { RunId(it.key) },
      messages = view(projection.messages, messages, ::messageInfo).mapKeysTo(LinkedHashMap()) { MessageId(it.key) },
      runtimeRequests = view(projection[Collection.RuntimeRequests], requests, ::requestInfo).mapKeysTo(LinkedHashMap()) { RuntimeRequestId(it.key) },
      subagents = projection[Collection.Subagents].values.associateByTo(LinkedHashMap()) { it.requireString("id") },
      hasOlderHistory = projection.hasMoreHistory,
    )
  }

  private fun <V> view(list: RecordList, cache: HashMap<String, Cached<V>>, parse: (JsonObject) -> V): Map<String, V> {
    val out = LinkedHashMap<String, V>(list.size * 2)
    for (record in list.values) {
      val id = record.requireString("id")
      val cached = cache[id]
      val value =
        if (cached != null && cached.source === record) cached.value
        else parse(record).also { cache[id] = Cached(record, it) }
      out[id] = value
    }
    if (cache.size > out.size) cache.keys.retainAll(out.keys)
    return out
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
}
