package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.testing.readTestResource
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

object FeedFixtures {
  const val BASE_MS = 1_797_321_600_000L
  val THREAD = ThreadId("t1")

  fun resource(name: String): String = readTestResource("feed/$name")

  fun load(name: String): FeedInput = input(Json.parseToJsonElement(resource(name)).jsonObject)

  fun input(root: JsonObject): FeedInput {
    val items = root["items"]?.jsonArray.orEmpty().mapIndexed { index, element -> item(element.jsonObject, index) }
    val runs =
      root["runs"]?.jsonArray.orEmpty().associate { element ->
        val run = element.jsonObject
        val id = RunId(run.string("id")!!)
        id to
          RunInfo(
            id = id,
            ordinal = run["ordinal"]!!.jsonPrimitive.long,
            status = run.string("status")!!,
            userMessageId = null,
            providerInstanceId = "codex",
            requestedAtEpochMs = run.seconds("startedAt"),
            startedAtEpochMs = run.seconds("startedAt"),
            completedAtEpochMs = run.seconds("completedAt"),
          )
      }
    val requests =
      root["runtimeRequests"]?.jsonArray.orEmpty().associate { element ->
        val request = element.jsonObject
        val id = RuntimeRequestId(request.string("id")!!)
        id to RuntimeRequestInfo(id, request.string("kind")!!, request.string("status")!!, request["responseCapability"] as? JsonObject, request.seconds("createdAt"))
      }
    return FeedInput(
      threadId = THREAD,
      visible = items.map { VisibleItem(THREAD, ItemId(it.string("id")!!), "visible", it) },
      runs = runs,
      messages = emptyMap<MessageId, MessageInfo>(),
      runtimeRequests = requests,
      subagents = emptyMap(),
      hasOlderHistory = false,
      retainedRequests =
        root["retained"]?.jsonArray.orEmpty().mapIndexed { index, element ->
          val retained = item(element.jsonObject, index)
          VisibleItem(THREAD, ItemId(retained.string("id")!!), "visible", retained)
        },
    )
  }

  fun item(shorthand: JsonObject, index: Int): JsonObject {
    val secondsAfterBase = shorthand["at"]?.jsonPrimitive?.longOrNull ?: index.toLong()
    val status = shorthand.string("status") ?: "completed"
    val stamp = JsonPrimitive(iso(BASE_MS + secondsAfterBase * 1000))
    return buildJsonObject {
      put("threadId", JsonPrimitive("t1"))
      put("runId", JsonNull)
      put("nodeId", JsonPrimitive("n1"))
      put("providerThreadId", JsonNull)
      put("providerTurnId", JsonNull)
      put("nativeItemRef", JsonNull)
      put("parentItemId", JsonNull)
      put("ordinal", JsonPrimitive(index + 1))
      put("title", JsonNull)
      put("startedAt", stamp)
      put("updatedAt", stamp)
      put("completedAt", if (status == "completed" || status == "failed" || status == "declined") stamp else JsonNull)
      put("status", JsonPrimitive(status))
      for ((key, value) in shorthand) if (key != "at") put(key, value)
    }
  }

  @OptIn(ExperimentalTime::class)
  fun iso(epochMs: Long): String = Instant.fromEpochMilliseconds(epochMs).toString()

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

  private fun JsonObject.seconds(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull?.let { BASE_MS + it * 1000 }

  private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
}

fun List<FeedRow>.describe(): String =
  joinToString("\n") { row ->
    val fold = row.foldKey?.let { "  [in $it]" } ?: ""
    "${row::class.simpleName} ${row.key}$fold"
  }

fun List<FeedRow>.visibleRows(): List<FeedRow> {
  val collapsed = filterIsInstance<RunFoldRow>().mapTo(HashSet()) { it.key }
  return filter { it.foldKey == null || it.foldKey !in collapsed }
}
