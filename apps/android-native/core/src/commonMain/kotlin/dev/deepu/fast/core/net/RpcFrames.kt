package dev.deepu.fast.core.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed interface ServerFrame {
  data class Chunk(val requestId: String, val values: List<JsonElement>) : ServerFrame

  data class Exit(val requestId: String, val result: ExitResult) : ServerFrame

  data class Defect(val defect: JsonElement) : ServerFrame

  data object Ping : ServerFrame

  data object Pong : ServerFrame

  data object Eof : ServerFrame

  data class Unknown(val tag: String?) : ServerFrame
}

sealed interface ExitResult {
  data class Success(val value: JsonElement) : ExitResult

  data class Failure(val causes: List<FailureCause>) : ExitResult
}

sealed interface FailureCause {
  data class Fail(val error: JsonElement) : FailureCause

  data class Die(val defect: JsonElement) : FailureCause

  data class Interrupt(val fiberId: JsonElement) : FailureCause

  data class Other(val raw: JsonElement) : FailureCause
}

fun ExitResult.Failure.describe(): String =
  causes.joinToString("; ") {
    when (it) {
      is FailureCause.Fail -> "Fail ${it.error}"
      is FailureCause.Die -> "Die ${it.defect}"
      is FailureCause.Interrupt -> "Interrupt"
      is FailureCause.Other -> "Other ${it.raw}"
    }
  }

object RpcFrames {
  fun parse(text: String): List<ServerFrame> =
    when (val root = WireJson.parseToJsonElement(text)) {
      is JsonArray -> root.map { parseOne(it) }
      else -> listOf(parseOne(root))
    }

  fun parseOne(element: JsonElement): ServerFrame {
    val frame = element as? JsonObject ?: throw MalformedWire("frame is not an object")
    return when (val tag = frame.string("_tag")) {
      "Chunk" ->
        ServerFrame.Chunk(
          requestId = frame.requestIdOf("requestId"),
          values = frame.array("values") ?: throw MalformedWire("chunk without values"),
        )
      "Exit" -> ServerFrame.Exit(frame.requestIdOf("requestId"), parseExit(frame.obj("exit")))
      "Defect" -> ServerFrame.Defect(frame["defect"] ?: JsonNull)
      "Ping" -> ServerFrame.Ping
      "Pong" -> ServerFrame.Pong
      "Eof" -> ServerFrame.Eof
      else -> ServerFrame.Unknown(tag)
    }
  }

  private fun JsonObject.requestIdOf(key: String): String {
    val id = this[key] as? JsonPrimitive ?: throw MalformedWire("missing $key")
    return id.content
  }

  private fun parseExit(exit: JsonObject?): ExitResult {
    if (exit == null) throw MalformedWire("exit without body")
    return when (exit.string("_tag")) {
      "Success" -> ExitResult.Success(exit["value"] ?: JsonNull)
      "Failure" -> {
        val causes = (exit["cause"] as? JsonArray).orEmpty().map { cause ->
          val obj = cause as? JsonObject
          when (obj?.string("_tag")) {
            "Fail" -> FailureCause.Fail(obj["error"] ?: JsonNull)
            "Die" -> FailureCause.Die(obj["defect"] ?: JsonNull)
            "Interrupt" -> FailureCause.Interrupt(obj["fiberId"] ?: JsonNull)
            else -> FailureCause.Other(cause)
          }
        }
        ExitResult.Failure(causes)
      }
      else -> throw MalformedWire("unknown exit ${exit.string("_tag")}")
    }
  }

  fun request(id: String, tag: String, payload: JsonObject): String =
    jsonObjectOf(
        "_tag" to JsonPrimitive("Request"),
        "id" to JsonPrimitive(id),
        "tag" to JsonPrimitive(tag),
        "payload" to payload,
        "headers" to JsonArray(emptyList()),
      )
      .toString()

  fun ack(requestId: String): String = """{"_tag":"Ack","requestId":${JsonPrimitive(requestId)}}"""

  fun interrupt(requestId: String): String = """{"_tag":"Interrupt","requestId":${JsonPrimitive(requestId)}}"""

  const val PING: String = """{"_tag":"Ping"}"""
}
