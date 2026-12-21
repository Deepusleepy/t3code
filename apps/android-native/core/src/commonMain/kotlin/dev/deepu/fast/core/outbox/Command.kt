package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.MessageId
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
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.SendTarget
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

/** A stored message as its row shows it, read from the payload that will be sent: its text, its files and the reply it goes to. */
data class MessageShown(val messageId: MessageId, val text: String, val attachments: List<AttachmentChip>, val target: SendTarget, val createdAtMs: Long)

/** Commands about the live state the user saw. They are sent only on a session their thread is current on and never replayed on their own. */
sealed interface ControlCommand {
  val thread: ThreadId

  data class Stop(override val thread: ThreadId, val run: RunId) : ControlCommand

  data class Respond(override val thread: ThreadId, val request: RuntimeRequestId, val decision: ApprovalDecision, val feedback: String?) : ControlCommand

  data class Answer(override val thread: ThreadId, val request: RuntimeRequestId, val answers: Map<String, AnswerValue>) : ControlCommand

  data class Dismiss(override val thread: ThreadId, val request: RuntimeRequestId) : ControlCommand

  /** Lets the thread's held queue start again. */
  data class ResumeQueue(override val thread: ThreadId) : ControlCommand

  /** Takes [run] out of the queue before it starts. */
  data class CancelQueued(override val thread: ThreadId, val run: RunId) : ControlCommand
}

internal data class ControlKey(val thread: ThreadId, val on: On, val target: String) {
  enum class On { Run, Request, Queue, QueuedRun }

  companion object {
    fun of(command: ControlCommand): ControlKey =
      when (command) {
        is ControlCommand.Stop -> ControlKey(command.thread, On.Run, command.run.value)
        is ControlCommand.Respond -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.Answer -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.Dismiss -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.ResumeQueue -> ControlKey(command.thread, On.Queue, "")
        is ControlCommand.CancelQueued -> ControlKey(command.thread, On.QueuedRun, command.run.value)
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

    /**
     * [request] as [state] shows it now, with the item its card was read from, or null when the thread does not hold it.
     * The card is the thread's last item of the request's own kind.
     */
    fun find(state: ThreadState, request: RuntimeRequestId): RequestRecord? {
      val record = state.requests[request.value] ?: return null
      val wantsInput = record.kind == RequestKind.UserInput
      var source: TurnItem? = null
      state.items.forEach { item ->
        val matches =
          when (item) {
            is TurnItem.ApprovalRequest -> !wantsInput && item.requestId == request
            is TurnItem.UserInputRequest -> wantsInput && item.requestId == request
            else -> false
          }
        if (matches) source = item
      }
      val card =
        when (val item = source) {
          is TurnItem.ApprovalRequest -> ShownCard.Approval(item.requestKind, item.prompt, item.reason, item.appName, item.options)
          is TurnItem.UserInputRequest -> ShownCard.Input(item.questions, item.messageResponseMode, item.answer)
          else -> null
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
  private const val IMAGE = "image"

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
      is ControlCommand.ResumeQueue -> base("queue.resume", commandId, command.thread) {}
      is ControlCommand.CancelQueued -> base("queued-run.cancel", commandId, command.thread) { put("runId", command.run.value) }
    }

  internal fun readControl(payload: String, commandId: String): ControlCommand? {
    val body = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject ?: return null
    val command = parseControl(body) ?: return null
    return command.takeIf { Json.parseToJsonElement(control(it, commandId)) == body }
  }

  private fun parseControl(body: JsonObject): ControlCommand? {
    val thread = body.text("threadId")?.let(::ThreadId) ?: return null
    val request = body.text("requestId")?.let(::RuntimeRequestId)
    return when (body.text("type")) {
      "run.interrupt" -> body.text("runId")?.let { ControlCommand.Stop(thread, RunId(it)) }
      "thread.user-input.dismiss" -> request?.let { ControlCommand.Dismiss(thread, it) }
      "queue.resume" -> ControlCommand.ResumeQueue(thread)
      "queued-run.cancel" -> body.text("runId")?.let { ControlCommand.CancelQueued(thread, RunId(it)) }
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

  internal fun shown(command: MessageCommand, messageId: String, createdAtMs: Long): MessageShown {
    val target =
      when (val mode = command.mode) {
        SendMode.Auto -> SendTarget.Auto
        SendMode.Queue -> SendTarget.Queue
        is SendMode.Steer -> SendTarget.Steer(mode.run)
        is SendMode.Restart -> SendTarget.Restart(mode.run)
      }
    return MessageShown(MessageId(messageId), command.text, command.attachments.map { AttachmentChip(it.id, it.name, it.mimeType, it.type == IMAGE) }, target, createdAtMs)
  }

  internal fun readMessage(payload: String, createdAtMs: Long): MessageShown? = parsed(payload)?.let { readMessage(it, createdAtMs) }

  internal fun readMessage(payload: String, createdAtMs: Long, thread: ThreadId, commandId: String, messageId: String): MessageShown? {
    val body = parsed(payload) ?: return null
    if (body.text("threadId") != thread.value || body.text("commandId") != commandId || body.text("messageId") != messageId) return null
    return readMessage(body, createdAtMs)
  }

  private fun parsed(payload: String): JsonObject? = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject

  private fun readMessage(body: JsonObject, createdAtMs: Long): MessageShown? {
    if (body.text("type") != "message.dispatch") return null
    if (body.text("threadId") == null || body.text("commandId") == null) return null
    val messageId = body.text("messageId") ?: return null
    val text = body.text("text")?.takeIf { it.isNotBlank() } ?: return null
    val attachments =
      when (val files = body["attachments"]) {
        null -> emptyList()
        is JsonArray -> files.map { attachmentChip(it) ?: return null }
        else -> return null
      }
    return MessageShown(MessageId(messageId), text, attachments, sendTarget(body) ?: return null, createdAtMs)
  }

  private fun sendTarget(body: JsonObject): SendTarget? {
    val mode = body["dispatchMode"] as? JsonObject ?: return null
    val run = mode.text("targetRunId")?.let(::RunId)
    if (mode.size != (if (run == null) 1 else 2)) return null
    val auto = body["deliveryIntent"]
    val queue = body["explicitQueue"]
    return when (mode.text("type")) {
      "start_immediately" -> if (run == null && queue == null && auto == JsonPrimitive("auto")) SendTarget.Auto else null
      "queue_after_active" -> if (run == null && auto == null && queue == JsonPrimitive(true)) SendTarget.Queue else null
      "steer_active" -> if (run != null && auto == null && queue == null) SendTarget.Steer(run) else null
      "restart_active" -> if (run != null && auto == null && queue == null) SendTarget.Restart(run) else null
      else -> null
    }
  }

  private fun attachmentChip(element: JsonElement): AttachmentChip? {
    val file = element as? JsonObject ?: return null
    val type = file.text("type") ?: return null
    val size = file["sizeBytes"] as? JsonPrimitive ?: return null
    if (size.isString || size.content.toLongOrNull() == null) return null
    return AttachmentChip(file.text("id") ?: return null, file.text("name") ?: return null, file.text("mimeType") ?: return null, type == IMAGE)
  }

  private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

  private fun answerValue(value: JsonElement): AnswerValue? =
    when (value) {
      is JsonPrimitive -> if (value.isString) AnswerValue.Single(value.content) else null
      is JsonArray -> AnswerValue.Multi(value.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return null })
      else -> null
    }

  internal fun targetRun(payload: String): RunId? =
    (((Json.parseToJsonElement(payload) as? JsonObject)?.get("dispatchMode") as? JsonObject)?.get("targetRunId") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::RunId)

  internal fun rekey(payload: String, commandId: String): String {
    val parsed = Json.parseToJsonElement(payload) as JsonObject
    return JsonObject(LinkedHashMap(parsed).apply { put("commandId", JsonPrimitive(commandId)) }).toString()
  }

  /** The same object the old builder wrote: the user looked at [thread], current, at [visitedAt]. */
  fun visit(commandId: String, thread: ThreadId, visitedAt: String): String =
    base("thread.visit", commandId, thread) {
      put("visitedAt", visitedAt)
      put("opened", true)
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
