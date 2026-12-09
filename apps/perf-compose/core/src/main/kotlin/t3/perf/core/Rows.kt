package t3.perf.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** One home-list row, one per thread. Only the fields the spike renders are kept. */
data class ThreadRow(
  val id: String,
  val projectId: String,
  val title: String,
  val status: String,
  val branch: String?,
  val updatedAt: String,
  val settled: Boolean,
  val archived: Boolean,
)

/** One timeline row, one per visible turn item (user message, assistant message, tool call, ...). */
data class ItemRow(
  val threadId: String,
  val id: String,
  val position: Int,
  val ordinal: Int,
  val type: String,
  val status: String,
  val title: String?,
  val text: String,
  val streaming: Boolean,
  val updatedAt: String,
)

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray
internal fun JsonElement?.str(): String? =
  (this as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull
internal fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
internal fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

object RowMapping {
  fun thread(json: JsonElement, location: String = "active"): ThreadRow? {
    val id = json["id"].str() ?: return null
    return ThreadRow(
      id = id,
      projectId = json["projectId"].str() ?: "",
      title = json["title"].str() ?: "",
      status = json["status"].str() ?: "idle",
      branch = json["branch"].str(),
      updatedAt = json["updatedAt"].str() ?: "",
      settled = json["settledAt"].str() != null || json["settledOverride"].str() == "settled",
      archived = location == "archive" || json["archivedAt"].str() != null,
    )
  }

  fun item(threadId: String, json: JsonElement, position: Int): ItemRow? {
    val id = json["id"].str() ?: return null
    val type = json["type"].str() ?: "unknown"
    val text = json["text"].str()
      ?: json["markdown"].str()
      ?: json["command"].str()
      ?: json["summary"].str()
      ?: ""
    return ItemRow(
      threadId = threadId,
      id = id,
      position = position,
      ordinal = json["ordinal"].long()?.toInt() ?: position,
      type = type,
      status = json["status"].str() ?: "",
      title = json["title"].str(),
      text = text,
      streaming = json["streaming"].bool() ?: (json["status"].str() == "in_progress"),
      updatedAt = json["updatedAt"].str() ?: "",
    )
  }
}
