package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.testing.readTestResource
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

object FeedFixtures {
  const val BASE_MS = 1_797_321_600_000L

  fun resource(name: String): String = readTestResource("feed/$name")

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
}
