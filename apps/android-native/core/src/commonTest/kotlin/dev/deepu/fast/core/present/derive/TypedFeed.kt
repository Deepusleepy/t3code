package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodeSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

object TypedFeed {
  fun load(name: String): ThreadState = state(Json.parseToJsonElement(FeedFixtures.resource(name)).jsonObject)

  fun state(root: JsonObject): ThreadState = decodeSnapshot(wire(root))

  fun inline(json: String): ThreadState = state(Json.parseToJsonElement(json).jsonObject)

  fun wire(root: JsonObject): String {
    val items = root.list("items").mapIndexed { index, element -> item(element.jsonObject, index) }
    val retained = root.list("retained").mapIndexed { index, element -> item(element.jsonObject, index) }
    val template = Golden.values("detail/snapshot-bounded").single()
    val projection = template.getValue("projection").jsonObject
    val next =
      JsonObject(
        projection +
          mapOf(
            "runs" to JsonArray(root.list("runs").map { run(it.jsonObject) }),
            "runtimeRequests" to JsonArray(root.list("runtimeRequests").map { request(it.jsonObject) }),
            "messages" to JsonArray(emptyList()),
            "turnItems" to JsonArray(items + retained),
            "visibleTurnItems" to
              buildJsonArray {
                items.forEachIndexed { index, item ->
                  add(
                    buildJsonObject {
                      put("position", JsonPrimitive(index))
                      put("visibility", JsonPrimitive("local"))
                      put("sourceThreadId", JsonPrimitive("t1"))
                      put("sourceItemId", item.getValue("id"))
                      put("item", item)
                    },
                  )
                }
              },
          ),
      )
    val value =
      JsonObject(
        template +
          mapOf(
            "projection" to next,
            "historyCursor" to JsonNull,
            "hasMoreHistory" to JsonPrimitive(false),
            "latestLocalTurnOrdinal" to JsonPrimitive(items.size),
          ),
      )
    return value.toString()
  }

  private fun item(shorthand: JsonObject, index: Int): JsonObject {
    val expanded = FeedFixtures.item(shorthand, index)
    val defaults = DEFAULTS[(expanded["type"] as JsonPrimitive).content] ?: return expanded
    return JsonObject(defaults + expanded)
  }

  private val DEFAULTS: Map<String, Map<String, JsonElement>> =
    mapOf(
      "user_message" to
        mapOf(
          "attachments" to JsonArray(emptyList()),
          "createdBy" to JsonPrimitive("user"),
          "creationSource" to JsonPrimitive("web"),
          "inputIntent" to JsonPrimitive("turn_start"),
        ),
      "assistant_message" to mapOf("streaming" to JsonPrimitive(false)),
      "reasoning" to mapOf("streaming" to JsonPrimitive(false)),
    )

  private fun run(shorthand: JsonObject): JsonObject = buildJsonObject {
    put("id", shorthand.getValue("id"))
    put("threadId", JsonPrimitive("t1"))
    put("ordinal", shorthand.getValue("ordinal"))
    put("providerInstanceId", JsonPrimitive("codex"))
    put("modelSelection", buildJsonObject {
      put("instanceId", JsonPrimitive("codex"))
      put("model", JsonPrimitive("gpt-5.4"))
    })
    put("userMessageId", JsonPrimitive("um-" + (shorthand.getValue("id") as JsonPrimitive).content))
    put("status", shorthand.getValue("status"))
    put("requestedAt", stamp(shorthand, if ("requestedAt" in shorthand) "requestedAt" else "startedAt"))
    put("startedAt", stamp(shorthand, "startedAt"))
    put("completedAt", stamp(shorthand, "completedAt"))
    shorthand["queuePosition"]?.let { put("queuePosition", it) }
    shorthand["queueHeld"]?.let { put("queueHeld", it) }
    shorthand["workspacePreparation"]?.let { put("workspacePreparation", it) }
  }

  private fun request(shorthand: JsonObject): JsonObject = buildJsonObject {
    put("id", shorthand.getValue("id"))
    put("nodeId", JsonPrimitive("n1"))
    put("providerTurnId", JsonNull)
    put("nativeRequestRef", JsonNull)
    put("kind", shorthand.getValue("kind"))
    put("status", shorthand.getValue("status"))
    put("responseCapability", shorthand["responseCapability"] ?: JsonNull)
    put("createdAt", stamp(shorthand, "createdAt"))
    put("resolvedAt", JsonNull)
  }

  private fun stamp(shorthand: JsonObject, key: String): JsonElement =
    (shorthand[key] as? JsonPrimitive)?.longOrNull?.let { JsonPrimitive(FeedFixtures.iso(FeedFixtures.BASE_MS + it * 1000)) } ?: JsonNull

  private fun JsonObject.list(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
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
