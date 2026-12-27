package dev.deepu.fast.core.testing

import dev.deepu.fast.core.net.WireJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Reads a file from the test resources by its path under the resources root. */
expect fun readTestResource(path: String): String

object Golden {
  fun text(name: String): String = readTestResource("golden/$name.json")

  fun json(name: String): JsonObject = WireJson.parseToJsonElement(text(name)) as JsonObject

  /** The fixture as the server sends it: one line, no insignificant whitespace. */
  fun wire(name: String): String = WireJson.parseToJsonElement(text(name)).toString()

  fun values(name: String): List<JsonObject> = (json(name)["values"] as JsonArray).map { it as JsonObject }

  fun manifest(): List<JsonObject> = ((json("manifest")["fixtures"]) as JsonArray).map { it as JsonObject }
}
