package dev.deepu.fast.core.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

val WireJson: Json = Json {
  ignoreUnknownKeys = true
  explicitNulls = false
  encodeDefaults = true
}

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonObject.requireString(key: String): String =
  string(key) ?: throw MalformedWire("missing string '$key'")

fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray

fun JsonObject.isNullOrAbsent(key: String): Boolean = this[key] == null || this[key] is JsonNull

fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

fun JsonObject.with(key: String, value: JsonElement): JsonObject {
  val copy = LinkedHashMap<String, JsonElement>(size + 1)
  copy.putAll(this)
  copy[key] = value
  return JsonObject(copy)
}

fun JsonObject.withAll(entries: Map<String, JsonElement>): JsonObject {
  val copy = LinkedHashMap<String, JsonElement>(size + entries.size)
  copy.putAll(this)
  copy.putAll(entries)
  return JsonObject(copy)
}

fun jsonObjectOf(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

fun String.toJson(): JsonPrimitive = JsonPrimitive(this)

class MalformedWire(message: String) : RuntimeException(message)
