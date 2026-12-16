package dev.deepu.fast.core.fakehost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** Server frames and record forms exactly as upstream's RPC layer and contracts write them. */
object HostWire {
  fun chunk(requestId: String, values: List<JsonElement>): String =
    obj("_tag" to str("Chunk"), "requestId" to str(requestId), "values" to JsonArray(values)).toString()

  fun exitSuccess(requestId: String, value: JsonElement): String = exit(requestId, obj("_tag" to str("Success"), "value" to value))

  fun exitFail(requestId: String, error: JsonObject): String = failure(requestId, obj("_tag" to str("Fail"), "error" to error))

  fun exitDie(requestId: String, defect: String): String = failure(requestId, obj("_tag" to str("Die"), "defect" to str(defect)))

  fun exitInterrupt(requestId: String): String = failure(requestId, obj("_tag" to str("Interrupt"), "fiberId" to JsonNull))

  const val PONG = """{"_tag":"Pong"}"""

  /** The thread stream's completion marker. */
  val threadSynchronized: JsonObject = obj("kind" to str("synchronized"))

  /** The shell stream's completion marker, with the replay high-water when the host verified one. */
  fun shellSynchronized(throughSequence: Long? = null): JsonObject =
    if (throughSequence == null) obj("kind" to str("synchronized")) else obj("kind" to str("synchronized"), "throughSequence" to JsonPrimitive(throughSequence))

  /** The dispatch failure upstream sends; its `cause` is a defect, which the wire carries as the error's name and message. */
  fun dispatchFailure(commandId: String, commandType: String, causeName: String, message: String = "Command rejected"): JsonObject =
    obj(
      "_tag" to str("OrchestrationV2DispatchCommandError"),
      "commandId" to str(commandId),
      "commandType" to str(commandType),
      "message" to str(message),
      "cause" to obj("name" to str(causeName), "message" to str(message)),
    )

  /**
   * Upstream `withRecordIdTable` encode: within [container] (or the value itself when null), each
   * record's `id`, `*Id` and `*Ids` values, and those of its `item`, become indexes into `ids`.
   */
  fun withIdTable(value: JsonObject, container: String?): JsonObject {
    val ids = ArrayList<JsonElement>()
    val index = HashMap<JsonPrimitive, Int>()
    fun ref(element: JsonElement): JsonElement {
      if (element !is JsonPrimitive || element is JsonNull || element.booleanOrNull != null && !element.isString) return element
      val position = index.getOrPut(element) { ids.add(element); ids.size - 1 }
      return JsonPrimitive(position)
    }
    fun record(record: JsonObject): JsonObject =
      JsonObject(
        record.mapValuesTo(LinkedHashMap()) { (key, field) ->
          when {
            key == "id" || key.endsWith("Id") -> ref(field)
            key.endsWith("Ids") && field is JsonArray -> JsonArray(field.map(::ref))
            key == "item" && field is JsonObject -> record(field)
            else -> field
          }
        }
      )
    fun intern(target: JsonObject): JsonObject =
      JsonObject(
        target.mapValuesTo(LinkedHashMap()) { (_, field) ->
          when (field) {
            is JsonArray -> JsonArray(field.map { if (it is JsonObject) record(it) else it })
            is JsonObject -> record(field)
            else -> field
          }
        }
      )
    val encoded =
      if (container == null) intern(value)
      else {
        val target = value[container] as? JsonObject ?: return value
        JsonObject(LinkedHashMap(value).apply { put(container, intern(target)) })
      }
    return JsonObject(LinkedHashMap(encoded).apply { put("ids", JsonArray(ids)) })
  }

  /**
   * Shapes scripted canonical thread-stream values for one subscription, as a host does for the
   * opt-ins in its request: the id table on bounded snapshots only, and the completion marker only when asked.
   */
  fun shapeThreadValues(request: JsonObject, values: List<JsonElement>): List<JsonElement> {
    val compactIds = request.flag("acceptCompactIds") && request.flag("acceptBoundedSnapshot")
    val marker = request.flag("requestCompletionMarker")
    return values.mapNotNull { value ->
      val kind = ((value as? JsonObject)?.get("kind") as? JsonPrimitive)?.content
      when {
        kind == "synchronized" && !marker -> null
        kind == "snapshot" && compactIds -> withIdTable(value as JsonObject, "projection")
        else -> value
      }
    }
  }

  fun shapeShellValues(request: JsonObject, values: List<JsonElement>): List<JsonElement> {
    val marker = request.flag("requestCompletionMarker")
    return values.filterNot { !marker && ((it as? JsonObject)?.get("kind") as? JsonPrimitive)?.content == "synchronized" }
  }

  fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true

  fun JsonObject.sequence(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

  private fun exit(requestId: String, exit: JsonObject) = obj("_tag" to str("Exit"), "requestId" to str(requestId), "exit" to exit).toString()

  private fun failure(requestId: String, cause: JsonObject) = exit(requestId, obj("_tag" to str("Failure"), "cause" to JsonArray(listOf(cause))))

  private fun obj(vararg fields: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*fields))

  private fun str(value: String) = JsonPrimitive(value)
}
