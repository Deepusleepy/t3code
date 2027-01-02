package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.picker.pick
import dev.deepu.fast.core.wire.RecordReader
import dev.deepu.fast.core.wire.StringPool
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault

/** How a message joins a thread. Each maps to exactly one wire form; none is rewritten into another. */
sealed interface SendMode {
  val targetRun: RunId?
    get() = null

  /** The server decides: start now, or steer or queue behind active work. */
  data object Auto : SendMode

  /** A separate turn after the active one, never a steer. */
  data object Queue : SendMode

  /** To the running agent, whatever run that is when it lands, or a turn of its own when none runs. */
  data object SteerNow : SendMode

  /** Into the run the user saw. */
  data class Steer(val run: RunId, val checkedOn: Long? = null) : SendMode {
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

/** A stored message as its row shows it, read from the payload that will be sent: its text, its files and how it joins the thread. */
data class MessageShown(val messageId: MessageId, val text: String, val attachments: List<AttachmentChip>, val mode: SendMode, val createdAtMs: Long)

/** Commands about the live state the user saw. They are sent only on a session their thread is current on and never replayed on their own. */
sealed interface ControlCommand {
  val thread: ThreadId

  /** [leftBehind]: [run] ended and what it left running is stopped, never the run itself. The wire form is the same. */
  data class Stop(override val thread: ThreadId, val run: RunId, val leftBehind: Boolean = false) : ControlCommand

  data class Respond(override val thread: ThreadId, val request: RuntimeRequestId, val decision: ApprovalDecision, val feedback: String?) : ControlCommand

  data class Answer(override val thread: ThreadId, val request: RuntimeRequestId, val answers: Map<String, AnswerValue>) : ControlCommand

  data class Dismiss(override val thread: ThreadId, val request: RuntimeRequestId) : ControlCommand

  /** Lets the thread's held queue start again. */
  data class ResumeQueue(override val thread: ThreadId) : ControlCommand

  /** Takes [run] out of the queue before it starts. */
  data class CancelQueued(override val thread: ThreadId, val run: RunId) : ControlCommand

  data class SendQueued(
    override val thread: ThreadId,
    val run: RunId,
    val into: RunId?,
    val restartForSkillAttemptId: String? = null,
    val observedAttemptId: String? = restartForSkillAttemptId,
  ) : ControlCommand

  data class MoveQueued(override val thread: ThreadId, val run: RunId, val before: RunId?) : ControlCommand

  /** Rewrites the queued [run]'s message. [attachments] are all it keeps; null leaves them as they are. */
  data class EditQueued(override val thread: ThreadId, val run: RunId, val text: String, val attachments: List<AttachmentRef>?, val dropped: Set<String> = emptySet(), val model: ModelPick? = null) : ControlCommand
}

internal data class ControlKey(val thread: ThreadId, val on: On, val target: String) {
  enum class On { Run, Background, Request, Queue, QueuedRun }

  val freedWhenSettled: Boolean
    get() = on == On.Queue || on == On.QueuedRun

  companion object {
    fun of(command: ControlCommand): ControlKey =
      when (command) {
        is ControlCommand.Stop -> ControlKey(command.thread, if (command.leftBehind) On.Background else On.Run, command.run.value)
        is ControlCommand.Respond -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.Answer -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.Dismiss -> ControlKey(command.thread, On.Request, command.request.value)
        is ControlCommand.ResumeQueue -> ControlKey(command.thread, On.Queue, "")
        is ControlCommand.CancelQueued -> ControlKey(command.thread, On.QueuedRun, command.run.value)
        is ControlCommand.SendQueued -> ControlKey(command.thread, On.QueuedRun, command.run.value)
        is ControlCommand.MoveQueued -> ControlKey(command.thread, On.QueuedRun, command.run.value)
        is ControlCommand.EditQueued -> ControlKey(command.thread, On.QueuedRun, command.run.value)
      }
  }
}

/** The part of a request's card the user reads and answers. Its header moves with every status tick and is left out. */
sealed interface ShownCard {
  data class Approval(
    val kind: RequestKind,
    val prompt: String?,
    val reason: String?,
    val appName: String?,
    val options: List<ApprovalOption>?,
    val pushHooks: PushHooks? = null,
    val fullAccessOverride: FullAccessOverride? = null,
  ) : ShownCard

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
          is TurnItem.ApprovalRequest -> ShownCard.Approval(item.requestKind, item.prompt, item.reason, item.appName, item.options, item.pushHooks, item.fullAccessOverride)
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

  /** The host refuses a message with more characters. */
  const val MAX_TEXT_CHARS = 120_000

  private const val IMAGE = ImageRules.WIRE_TYPE

  fun message(command: MessageCommand, commandId: String, messageId: String): String =
    buildString(command.text.length + 256) {
      append("{\"type\":\"message.dispatch\",\"createdBy\":\"user\",\"creationSource\":\"mobile\",\"commandId\":")
      JsonWriter.quote(this, commandId)
      append(",\"threadId\":")
      JsonWriter.quote(this, command.thread.value)
      append(",\"messageId\":")
      JsonWriter.quote(this, messageId)
      append(",\"text\":")
      JsonWriter.quote(this, command.text)
      append(",\"attachments\":")
      appendAttachments(command.attachments)
      append(",\"dispatchMode\":")
      when (val mode = command.mode) {
        SendMode.Auto -> {
          appendDispatchMode("start_immediately", null)
          append(",\"deliveryIntent\":\"auto\"")
        }
        SendMode.SteerNow -> {
          appendDispatchMode("start_immediately", null)
          append(",\"deliveryIntent\":\"steer\"")
        }
        SendMode.Queue -> {
          appendDispatchMode("queue_after_active", null)
          append(",\"explicitQueue\":true")
        }
        is SendMode.Steer -> appendDispatchMode("steer_active", mode.run)
        is SendMode.Restart -> appendDispatchMode("restart_active", mode.run)
      }
      append('}')
    }

  fun control(command: ControlCommand, commandId: String): String =
    when (command) {
      is ControlCommand.Stop ->
        base("run.interrupt", commandId, command.thread) {
          append(",\"runId\":")
          JsonWriter.quote(this, command.run.value)
          append(",\"holdQueue\":true")
        }
      is ControlCommand.Respond ->
        base("runtime-request.respond", commandId, command.thread) {
          append(",\"requestId\":")
          JsonWriter.quote(this, command.request.value)
          append(",\"decision\":")
          JsonWriter.quote(this, command.decision.wire)
          if (!command.feedback.isNullOrBlank()) {
            append(",\"feedback\":")
            JsonWriter.quote(this, command.feedback)
          }
        }
      is ControlCommand.Answer ->
        base("runtime-request.respond", commandId, command.thread) {
          append(",\"requestId\":")
          JsonWriter.quote(this, command.request.value)
          append(",\"answers\":{")
          var first = true
          for ((k, answer) in command.answers) {
            if (!first) append(',')
            first = false
            JsonWriter.quote(this, k)
            append(':')
            appendAnswerValue(answer)
          }
          append('}')
        }
      is ControlCommand.Dismiss ->
        base("thread.user-input.dismiss", commandId, command.thread) {
          append(",\"requestId\":")
          JsonWriter.quote(this, command.request.value)
        }
      is ControlCommand.ResumeQueue -> base("queue.resume", commandId, command.thread) {}
      is ControlCommand.CancelQueued ->
        base("queued-run.cancel", commandId, command.thread) {
          appendMember("runId", command.run.value)
        }
      is ControlCommand.SendQueued ->
        if (command.into == null) base("queued-run.start", commandId, command.thread) { appendMember("runId", command.run.value) }
        else {
          base("queued-message.promote-to-steer", commandId, command.thread) {
            appendMember("queuedRunId", command.run.value)
            appendMember("targetRunId", command.into.value)
            command.restartForSkillAttemptId?.let { appendMember("restartForSkillAttemptId", it) }
          }
        }
      is ControlCommand.MoveQueued ->
        base("queued-run.reorder", commandId, command.thread) {
          appendMember("runId", command.run.value)
          if (command.before == null) append(",\"beforeRunId\":null") else appendMember("beforeRunId", command.before.value)
        }
      is ControlCommand.EditQueued ->
        base("queued-run.edit", commandId, command.thread) {
          appendMember("runId", command.run.value)
          appendMember("text", command.text)
          command.model?.let { pick ->
            append(",\"modelSelection\":{\"instanceId\":")
            JsonWriter.quote(this, pick.instanceId)
            appendMember("model", pick.model)
            pick.options?.let { append(",\"options\":").append(it.encodeOptions()) }
            append('}')
          }
          if (command.attachments != null) {
            append(",\"attachments\":")
            appendAttachments(command.attachments)
          }
        }
    }

  internal val SESSION_REDIRECT = Blob.adopt(byteArrayOf(2))
  private val BACKGROUND_STOP = Blob.adopt(byteArrayOf(1))

  internal fun controlContext(command: ControlCommand): Blob? =
    when {
      command is ControlCommand.EditQueued && command.dropped.isNotEmpty() ->
        Blob.adopt(command.dropped.joinToString(",", "[", "]") { JsonWriter.quote(it) }.encodeToByteArray())
      command is ControlCommand.Stop && command.leftBehind -> BACKGROUND_STOP
      command is ControlCommand.SendQueued && command.observedAttemptId != null -> Blob.adopt(command.observedAttemptId.encodeToByteArray())
      else -> null
    }

  /** A stored control, or null unless [control] writes exactly [payload] for it. */
  internal fun readControl(payload: String, commandId: String, context: Blob? = null): ControlCommand? =
    try {
      val r = JsonReader(payload)
      val fields = HashMap<String, String>()
      var model: ModelPick? = null
      var answers: Map<String, AnswerValue>? = null
      var attachments: List<AttachmentRef>? = null
      r.beginObject()
      while (true) {
        val key = r.nextKeyString() ?: break
        when (key) {
          "modelSelection" -> model = RecordReader(r, StringPool(), null).selection().pick()
          "answers" -> answers = readAnswers(r)
          "attachments" -> attachments = readAttachments(r)
          else -> if (r.isString()) fields[key] = r.readString() else r.skipValue()
        }
      }
      val thread = ThreadId(fields["threadId"].orEmpty())
      val run = RunId(fields["runId"].orEmpty())
      val request = RuntimeRequestId(fields["requestId"].orEmpty())
      val decision = ApprovalDecision.entries.firstOrNull { it.wire == fields["decision"] }
      val command =
        when (fields["type"]) {
          "run.interrupt" -> ControlCommand.Stop(thread, run, leftBehind = context == BACKGROUND_STOP)
          "thread.user-input.dismiss" -> ControlCommand.Dismiss(thread, request)
          "queue.resume" -> ControlCommand.ResumeQueue(thread)
          "queued-run.cancel" -> ControlCommand.CancelQueued(thread, run)
          "queued-run.start" -> ControlCommand.SendQueued(thread, run, null)
          "queued-message.promote-to-steer" -> ControlCommand.SendQueued(thread, RunId(fields["queuedRunId"].orEmpty()), RunId(fields["targetRunId"].orEmpty()), fields["restartForSkillAttemptId"], fields["restartForSkillAttemptId"] ?: context?.shared()?.decodeToString())
          "queued-run.reorder" -> ControlCommand.MoveQueued(thread, run, fields["beforeRunId"]?.let(::RunId))
          "queued-run.edit" -> fields["text"]?.takeIf { it.isNotBlank() }?.let { text ->
            val dropped = context?.let {
              val ids = JsonReader(it.shared().decodeToString())
              ids.beginArray()
              buildSet { while (ids.nextElement()) add(ids.readString()) }.also { ids.expectEnd() }
            }.orEmpty()
            ControlCommand.EditQueued(thread, run, text, attachments, dropped, model)
          }
          "runtime-request.respond" -> answers?.let { ControlCommand.Answer(thread, request, it) } ?: decision?.let { ControlCommand.Respond(thread, request, it, fields["feedback"]) }
          else -> null
        }
      command?.takeIf { control(it, commandId) == payload }
    } catch (_: WireFault) {
      null
    }

  private fun readAnswers(r: JsonReader): Map<String, AnswerValue> {
    val answers = LinkedHashMap<String, AnswerValue>()
    r.beginObject()
    while (true) {
      val question = r.nextKeyString() ?: return answers
      answers[question] =
        if (r.isString()) {
          AnswerValue.Single(r.readString())
        } else {
          r.beginArray()
          AnswerValue.Multi(buildList { while (r.nextElement()) add(r.readString()) })
        }
    }
  }

  internal fun shown(command: MessageCommand, messageId: String, createdAtMs: Long): MessageShown =
    MessageShown(MessageId(messageId), command.text, chips(command.attachments), command.mode, createdAtMs)

  private fun chips(refs: List<AttachmentRef>) = refs.mapIndexed { index, it -> AttachmentChip(it.id, it.name, it.mimeType, it.type == IMAGE, it.sizeBytes, index) }

  internal fun readMessage(payload: String, createdAtMs: Long): MessageShown? {
    return try {
      val r = JsonReader(payload)
      var type: String? = null
      var threadId: String? = null
      var commandId: String? = null
      var messageId: String? = null
      var text: String? = null
      var attachments: List<AttachmentRef> = emptyList()
      var modeType: String? = null
      var run: RunId? = null
      var deliveryIntent: String? = null
      var explicitQueue: Boolean? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(MessageWireKeys)) {
          JsonReader.END -> break
          MessageWireKeys.type -> type = r.readString()
          MessageWireKeys.threadId -> threadId = r.readString()
          MessageWireKeys.commandId -> commandId = r.readString()
          MessageWireKeys.messageId -> messageId = r.readString()
          MessageWireKeys.text -> text = r.readString()
          MessageWireKeys.attachments -> attachments = readAttachments(r)
          MessageWireKeys.dispatchMode -> {
            r.beginObject()
            while (true) {
              when (r.nextKeyString() ?: break) {
                "type" -> modeType = r.readString()
                "targetRunId" -> run = RunId(r.readString())
                else -> return null
              }
            }
          }
          MessageWireKeys.deliveryIntent -> deliveryIntent = r.readString()
          MessageWireKeys.explicitQueue -> explicitQueue = r.readBoolean()
          else -> r.skipValue()
        }
      }
      r.expectEnd()
      val intoRun = run?.takeIf { deliveryIntent == null && explicitQueue == null }
      val mode =
        when (modeType) {
          "start_immediately" -> when {
            run != null || explicitQueue != null -> null
            deliveryIntent == "auto" -> SendMode.Auto
            deliveryIntent == "steer" -> SendMode.SteerNow
            else -> null
          }
          "queue_after_active" -> SendMode.Queue.takeIf { run == null && deliveryIntent == null && explicitQueue == true }
          "steer_active" -> intoRun?.let(SendMode::Steer)
          "restart_active" -> intoRun?.let(SendMode::Restart)
          else -> null
        }
      if (type != "message.dispatch" || threadId == null || commandId == null || messageId == null || mode == null || text == null) null
      else if (attachments.any { it.type.isEmpty() || it.id.isEmpty() } || (text.isBlank() && attachments.isEmpty())) null
      else MessageShown(MessageId(messageId), text, chips(attachments), mode, createdAtMs)
    } catch (_: WireFault) {
      null
    }
  }

  internal fun rekey(payload: String, commandId: String): String = replaced(payload, "commandId", JsonWriter.quote(commandId))

  /** The ids of [payload]'s attachments that are still this device's own images, in order. */
  internal fun localImages(payload: String): List<String> = attachmentRefs(payload).map { it.id }.filter(ImageRules::isLocal)

  /** [payload] with each of its attachments that [uploads] names replaced by the host's reference. */
  internal fun withUploads(payload: String, uploads: Map<String, AttachmentRef>): String =
    withAttachments(payload, attachmentRefs(payload).map { uploads[it.id] ?: it })

  /** [payload] with its attachments named by the local images they were made from, which are [images] in the same order. */
  internal fun withLocals(payload: String, images: List<AttachmentRef>): String {
    val current = attachmentRefs(payload)
    return if (current.size != images.size) payload else withAttachments(payload, images)
  }

  private fun withAttachments(payload: String, refs: List<AttachmentRef>): String =
    replaced(payload, "attachments", buildString(refs.size * 128 + 2) { appendAttachments(refs) })

  private fun attachmentRefs(payload: String): List<AttachmentRef> {
    val r = JsonReader(payload)
    r.beginObject()
    while (true) {
      val key = r.nextKeyString() ?: return emptyList()
      if (key == "attachments" && r.isArray()) return readAttachments(r)
      r.skipValue()
    }
  }

  /** The attachments of a raw `ChatAttachment` array. */
  internal fun attachmentList(raw: String): List<AttachmentRef> = readAttachments(JsonReader(raw))

  private fun readAttachments(r: JsonReader): List<AttachmentRef> {
    val out = ArrayList<AttachmentRef>()
    r.beginArray()
    while (r.nextElement()) {
      var type = ""
      var id = ""
      var name = ""
      var mimeType = ""
      var sizeBytes = 0L
      r.beginObject()
      while (true) {
        when (r.nextKeyString() ?: break) {
          "type" -> type = r.readString()
          "id" -> id = r.readString()
          "name" -> name = r.readString()
          "mimeType" -> mimeType = r.readString()
          "sizeBytes" -> sizeBytes = r.readLong()
          else -> r.skipValue()
        }
      }
      out += AttachmentRef(type, id, name, mimeType, sizeBytes)
    }
    return out
  }

  private fun replaced(payload: String, name: String, raw: String): String {
    val r = JsonReader(payload)
    val entries = LinkedHashMap<String, String>()
    r.beginObject()
    while (true) {
      val key = r.nextKeyString() ?: break
      entries[key] = r.readRaw()
    }
    r.expectEnd()
    entries[name] = raw
    return buildString(payload.length + 32) {
      append('{')
      var first = true
      for ((k, raw) in entries) {
        if (!first) append(',')
        first = false
        JsonWriter.quote(this, k)
        append(':')
        append(raw)
      }
      append('}')
    }
  }

  /** The same object the old builder wrote: the user looked at [thread], current, at [visitedAt]. */
  fun visit(commandId: String, thread: ThreadId, visitedAt: String): String =
    base("thread.visit", commandId, thread) {
      append(",\"visitedAt\":")
      JsonWriter.quote(this, visitedAt)
      append(",\"opened\":true")
    }

  private inline fun base(type: String, commandId: String, thread: ThreadId, rest: StringBuilder.() -> Unit): String =
    buildString(192) {
      append("{\"type\":")
      JsonWriter.quote(this, type)
      append(",\"commandId\":")
      JsonWriter.quote(this, commandId)
      append(",\"threadId\":")
      JsonWriter.quote(this, thread.value)
      rest()
      append('}')
    }

  private fun StringBuilder.appendMember(name: String, value: String) {
    append(",\"").append(name).append("\":")
    JsonWriter.quote(this, value)
  }

  private fun StringBuilder.appendDispatchMode(type: String, target: RunId?) {
    append("{\"type\":")
    JsonWriter.quote(this, type)
    if (target != null) {
      append(",\"targetRunId\":")
      JsonWriter.quote(this, target.value)
    }
    append('}')
  }

  /** A JSON array of [refs] in the wire's `ChatAttachment` shape. */
  fun attachments(refs: List<AttachmentRef>): String = buildString(refs.size * 128 + 2) { appendAttachments(refs) }

  private fun StringBuilder.appendAttachments(refs: List<AttachmentRef>) {
    append('[')
    for (i in refs.indices) {
      if (i > 0) append(',')
      appendAttachment(refs[i])
    }
    append(']')
  }

  private fun StringBuilder.appendAttachment(ref: AttachmentRef) {
    append("{\"type\":")
    JsonWriter.quote(this, ref.type)
    append(",\"id\":")
    JsonWriter.quote(this, ref.id)
    append(",\"name\":")
    JsonWriter.quote(this, ref.name)
    append(",\"mimeType\":")
    JsonWriter.quote(this, ref.mimeType)
    append(",\"sizeBytes\":")
    append(ref.sizeBytes)
    append('}')
  }

  private fun StringBuilder.appendAnswerValue(value: AnswerValue) {
    when (value) {
      is AnswerValue.Single -> JsonWriter.quote(this, value.value)
      is AnswerValue.Multi -> {
        append('[')
        val unique = value.values.distinct()
        for (i in unique.indices) {
          if (i > 0) append(',')
          JsonWriter.quote(this, unique[i])
        }
        append(']')
      }
    }
  }
}

private object MessageWireKeys : KeyTable("messageCommand") {
  val type = key("type")
  val threadId = key("threadId")
  val commandId = key("commandId")
  val messageId = key("messageId")
  val text = key("text")
  val attachments = key("attachments")
  val dispatchMode = key("dispatchMode")
  val deliveryIntent = key("deliveryIntent")
  val explicitQueue = key("explicitQueue")
}
