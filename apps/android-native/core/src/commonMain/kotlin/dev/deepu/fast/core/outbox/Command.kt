package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How a message joins a thread. Each maps to exactly one wire form; none is rewritten into another. */
sealed interface SendMode {
  val targetRun: RunId?
    get() = null

  /** The server decides: start now, or steer or queue behind active work. */
  data object Auto : SendMode

  /** A separate turn after the active one, never a steer. */
  data object Queue : SendMode

  /** Into the run the user saw. */
  data class Steer(val run: RunId) : SendMode {
    override val targetRun: RunId
      get() = run
  }

  /** Restarts the run the user saw with this message. */
  data class Restart(val run: RunId) : SendMode {
    override val targetRun: RunId
      get() = run
  }
}

/** An attachment the host already stores, in the wire's `ChatAttachment` shape. */
data class AttachmentRef(val type: String, val id: String, val name: String, val mimeType: String, val sizeBytes: Long)

enum class ApprovalDecision(val wire: String) {
  Accept("accept"),
  AcceptForSession("acceptForSession"),
  AcceptAlways("acceptAlways"),
  Decline("decline"),
  Cancel("cancel"),
}

sealed interface AnswerValue {
  data class Single(val value: String) : AnswerValue

  data class Multi(val values: List<String>) : AnswerValue
}

/** A durable message send. The outbox assigns its message and command ids. */
data class MessageCommand(val thread: ThreadId, val text: String, val attachments: List<AttachmentRef>, val mode: SendMode)

/** Commands about the live state the user saw. They are sent only on a session their thread is current on and never replayed on their own. */
sealed interface ControlCommand {
  val thread: ThreadId

  data class Stop(override val thread: ThreadId, val run: RunId) : ControlCommand

  data class Respond(override val thread: ThreadId, val request: RuntimeRequestId, val decision: ApprovalDecision, val feedback: String?) : ControlCommand

  data class Answer(override val thread: ThreadId, val request: RuntimeRequestId, val answers: Map<String, AnswerValue>) : ControlCommand

  data class Dismiss(override val thread: ThreadId, val request: RuntimeRequestId) : ControlCommand
}

/** What one control is about: a request, or a run for a stop. A thread holds at most one control per key. */
internal data class ControlKey(val thread: ThreadId, val stop: Boolean, val target: String) {
  companion object {
    fun of(command: ControlCommand): ControlKey =
      when (command) {
        is ControlCommand.Stop -> ControlKey(command.thread, stop = true, command.run.value)
        is ControlCommand.Respond -> ControlKey(command.thread, stop = false, command.request.value)
        is ControlCommand.Answer -> ControlKey(command.thread, stop = false, command.request.value)
        is ControlCommand.Dismiss -> ControlKey(command.thread, stop = false, command.request.value)
      }
  }
}

/** The part of a request's card the user reads and answers. Its header moves with every status tick and is left out. */
sealed interface ShownCard {
  data class Approval(val kind: RequestKind, val prompt: String?, val reason: String?, val appName: String?, val options: List<ApprovalOption>?) : ShownCard

  data class Input(val questions: List<Question>, val messageResponseMode: Boolean, val answer: RawJson?) : ShownCard
}

/**
 * A request as it was shown when the user decided on it: every field a decision depends on, compared
 * field by field. A decision goes, or goes again, only while the thread still shows exactly this.
 */
data class RequestShown(val request: RuntimeRequest, val card: ShownCard?) {
  companion object {
    /** [request] as [state] shows it now, or null when the thread does not hold it. */
    fun of(state: ThreadState, request: RuntimeRequestId): RequestShown? = find(state, request)?.shown

    /** [request] as [state] shows it now, with the item its card was read from, or null when the thread does not hold it. */
    fun find(state: ThreadState, request: RuntimeRequestId): RequestRecord? {
      val record = state.requests[request.value] ?: return null
      var card: ShownCard? = null
      var source: TurnItem? = null
      state.items.any { item ->
        card =
          when (item) {
            is TurnItem.ApprovalRequest -> if (item.requestId == request) ShownCard.Approval(item.requestKind, item.prompt, item.reason, item.appName, item.options) else null
            is TurnItem.UserInputRequest -> if (item.requestId == request) ShownCard.Input(item.questions, item.messageResponseMode, item.answer) else null
            else -> null
          }
        if (card != null) source = item
        card != null
      }
      return RequestRecord(RequestShown(record, card), source)
    }
  }
}

/** A request as shown, and the item its card came from. The card's title is read from [item]; everything a decision depends on is in [shown]. */
data class RequestRecord(val shown: RequestShown, val item: TurnItem?)

/** `orchestration.dispatchCommand` payloads, byte-stable for a given command and ids. */
object CommandWire {
  const val DISPATCH = "orchestration.dispatchCommand"

  fun message(command: MessageCommand, commandId: String, messageId: String): String =
    buildJsonObject {
        put("type", "message.dispatch")
        put("createdBy", "user")
        put("creationSource", "mobile")
        put("commandId", commandId)
        put("threadId", command.thread.value)
        put("messageId", messageId)
        put("text", command.text)
        put("attachments", buildJsonArray { command.attachments.forEach { add(attachment(it)) } })
        when (val mode = command.mode) {
          SendMode.Auto -> {
            put("dispatchMode", dispatchMode("start_immediately"))
            put("deliveryIntent", "auto")
          }
          SendMode.Queue -> {
            put("dispatchMode", dispatchMode("queue_after_active"))
            put("explicitQueue", true)
          }
          is SendMode.Steer -> put("dispatchMode", dispatchMode("steer_active", mode.run))
          is SendMode.Restart -> put("dispatchMode", dispatchMode("restart_active", mode.run))
        }
      }
      .toString()

  fun control(command: ControlCommand, commandId: String): String =
    when (command) {
      is ControlCommand.Stop -> base("run.interrupt", commandId, command.thread) { put("runId", command.run.value); put("holdQueue", true) }
      is ControlCommand.Respond ->
        base("runtime-request.respond", commandId, command.thread) {
          put("requestId", command.request.value)
          put("decision", command.decision.wire)
          if (!command.feedback.isNullOrBlank()) put("feedback", command.feedback)
        }
      is ControlCommand.Answer ->
        base("runtime-request.respond", commandId, command.thread) {
          put("requestId", command.request.value)
          put("answers", JsonObject(command.answers.mapValuesTo(LinkedHashMap()) { (_, answer) -> answer.wire() }))
        }
      is ControlCommand.Dismiss -> base("thread.user-input.dismiss", commandId, command.thread) { put("requestId", command.request.value) }
    }

  /** The command [control] wrote into [payload], or null for anything it could not have written. */
  internal fun readControl(payload: String): ControlCommand? {
    val body = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject ?: return null
    val thread = body.text("threadId")?.let(::ThreadId) ?: return null
    if (body.text("commandId") == null) return null
    val request = body.text("requestId")?.let(::RuntimeRequestId)
    return when (body.text("type")) {
      "run.interrupt" -> body.text("runId")?.let { ControlCommand.Stop(thread, RunId(it)) }
      "thread.user-input.dismiss" -> request?.let { ControlCommand.Dismiss(thread, it) }
      "runtime-request.respond" -> {
        request ?: return null
        val answers = body["answers"]
        if (answers != null) {
          val values = (answers as? JsonObject)?.mapValues { (_, value) -> answerValue(value) ?: return null } ?: return null
          ControlCommand.Answer(thread, request, values)
        } else {
          val decision = ApprovalDecision.entries.firstOrNull { it.wire == body.text("decision") } ?: return null
          ControlCommand.Respond(thread, request, decision, body.text("feedback"))
        }
      }
      else -> null
    }
  }

  private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

  private fun answerValue(value: JsonElement): AnswerValue? =
    when (value) {
      is JsonPrimitive -> if (value.isString) AnswerValue.Single(value.content) else null
      is JsonArray -> AnswerValue.Multi(value.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return null })
      else -> null
    }

  /** The run a stored message was aimed at, or null for one the host may place itself. */
  internal fun targetRun(payload: String): RunId? =
    (((Json.parseToJsonElement(payload) as? JsonObject)?.get("dispatchMode") as? JsonObject)?.get("targetRunId") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::RunId)

  internal fun rekey(payload: String, commandId: String): String {
    val parsed = Json.parseToJsonElement(payload) as JsonObject
    return JsonObject(LinkedHashMap(parsed).apply { put("commandId", JsonPrimitive(commandId)) }).toString()
  }

  private inline fun base(type: String, commandId: String, thread: ThreadId, rest: JsonObjectBuilder.() -> Unit): String =
    buildJsonObject {
        put("type", type)
        put("commandId", commandId)
        put("threadId", thread.value)
        rest()
      }
      .toString()

  private fun dispatchMode(type: String, target: RunId? = null): JsonObject =
    buildJsonObject {
      put("type", type)
      if (target != null) put("targetRunId", target.value)
    }

  private fun attachment(ref: AttachmentRef): JsonObject =
    buildJsonObject {
      put("type", ref.type)
      put("id", ref.id)
      put("name", ref.name)
      put("mimeType", ref.mimeType)
      put("sizeBytes", ref.sizeBytes)
    }

  private fun AnswerValue.wire(): JsonElement =
    when (this) {
      is AnswerValue.Single -> JsonPrimitive(value)
      is AnswerValue.Multi -> JsonArray(values.distinct().map(::JsonPrimitive))
    }
}
