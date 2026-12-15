package dev.deepu.fast.core.commands

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalDecision
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val DISPATCH_COMMAND = "orchestration.dispatchCommand"
const val DISPATCH_KIND = "message.dispatch"

object Ids {
  private const val HEX = "0123456789abcdef"

  /** A random UUIDv4 string; command and message ids must be globally unique and never reused. */
  fun uuid(random: Random = Random.Default): String {
    val bytes = random.nextBytes(16)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    return buildString(36) {
      for ((index, byte) in bytes.withIndex()) {
        if (index == 4 || index == 6 || index == 8 || index == 10) append('-')
        append(HEX[(byte.toInt() shr 4) and 0xf])
        append(HEX[byte.toInt() and 0xf])
      }
    }
  }
}

/** Builds `orchestration.dispatchCommand` payloads exactly as the wire expects them, with no wrapper. */
object CommandPayloads {
  private fun base(type: String, commandId: String, threadId: ThreadId, vararg rest: Pair<String, JsonElement>) =
    JsonObject(linkedMapOf("type" to JsonPrimitive(type), "commandId" to JsonPrimitive(commandId), "threadId" to JsonPrimitive(threadId.value), *rest))

  fun send(commandId: String, threadId: ThreadId, messageId: String, text: String): JsonObject =
    JsonObject(
      linkedMapOf(
        "type" to JsonPrimitive("message.dispatch"),
        "createdBy" to JsonPrimitive("user"),
        "creationSource" to JsonPrimitive("mobile"),
        "commandId" to JsonPrimitive(commandId),
        "threadId" to JsonPrimitive(threadId.value),
        "messageId" to JsonPrimitive(messageId),
        "text" to JsonPrimitive(text),
        "attachments" to JsonArray(emptyList()),
        "dispatchMode" to JsonObject(mapOf("type" to JsonPrimitive("start_immediately"))),
        "deliveryIntent" to JsonPrimitive("auto"),
      )
    )

  fun stopThread(commandId: String, threadId: ThreadId) = base("thread.stop", commandId, threadId)

  fun interruptRun(commandId: String, threadId: ThreadId, runId: RunId) = base("run.interrupt", commandId, threadId, "runId" to JsonPrimitive(runId.value))

  fun respond(commandId: String, threadId: ThreadId, requestId: RuntimeRequestId, decision: ApprovalDecision, feedback: String?): JsonObject {
    val fields = mutableListOf<Pair<String, JsonElement>>("requestId" to JsonPrimitive(requestId.value), "decision" to JsonPrimitive(decision.wire))
    if (!feedback.isNullOrBlank()) fields += "feedback" to JsonPrimitive(feedback)
    return base("runtime-request.respond", commandId, threadId, *fields.toTypedArray())
  }

  fun answer(commandId: String, threadId: ThreadId, requestId: RuntimeRequestId, answers: Map<String, Answer>): JsonObject {
    val encoded =
      answers.mapValuesTo(LinkedHashMap()) { (_, answer) ->
        when (answer) {
          is Answer.Single -> JsonPrimitive(answer.value)
          is Answer.Multi -> JsonArray(answer.values.distinct().map(::JsonPrimitive))
        }
      }
    return base("runtime-request.respond", commandId, threadId, "requestId" to JsonPrimitive(requestId.value), "answers" to JsonObject(encoded))
  }

  fun dismissQuestion(commandId: String, threadId: ThreadId, requestId: RuntimeRequestId) =
    base("thread.user-input.dismiss", commandId, threadId, "requestId" to JsonPrimitive(requestId.value))

  fun visit(commandId: String, threadId: ThreadId, visitedAt: String) =
    base("thread.visit", commandId, threadId, "visitedAt" to JsonPrimitive(visitedAt), "opened" to JsonPrimitive(true))
}
