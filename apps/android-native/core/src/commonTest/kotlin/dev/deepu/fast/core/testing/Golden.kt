package dev.deepu.fast.core.testing

import dev.deepu.fast.core.net.WireJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Reads a file from the test resources by its path under the resources root. */
expect fun readTestResource(path: String): String

internal expect fun <K : Any, V : Any> goldenCache(): MutableMap<K, V>

object Golden {
  private val texts = goldenCache<String, String>()
  private val jsons = goldenCache<String, JsonObject>()
  private val wires = goldenCache<String, String>()
  private val valueLists = goldenCache<String, List<JsonObject>>()

  fun text(name: String): String = texts[name] ?: readTestResource("golden/$name.json").also { texts[name] = it }

  fun json(name: String): JsonObject = jsons[name] ?: (WireJson.parseToJsonElement(text(name)) as JsonObject).also { jsons[name] = it }

  /** The fixture as the server sends it: one line, no insignificant whitespace. */
  fun wire(name: String): String = wires[name] ?: WireJson.parseToJsonElement(text(name)).toString().also { wires[name] = it }

  fun values(name: String): List<JsonObject> = valueLists[name] ?: (json(name)["values"] as JsonArray).map { it as JsonObject }.also { valueLists[name] = it }

  fun manifest(): List<JsonObject> = ((json("manifest")["fixtures"]) as JsonArray).map { it as JsonObject }
}
