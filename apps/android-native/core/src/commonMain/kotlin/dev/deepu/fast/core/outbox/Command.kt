package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.SendTarget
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

  /** [leftBehind]: [run] ended and what it left running is stopped, never the run itself. The wire form is the same. */
  data class Stop(override val thread: ThreadId, val run: RunId, val leftBehind: Boolean = false) : ControlCommand

  data class Respond(override val thread: ThreadId, val request: RuntimeRequestId, val decision: ApprovalDecision, val feedback: String?) : ControlCommand

  data class Answer(override val thread: ThreadId, val request: RuntimeRequestId, val answers: Map<String, AnswerValue>) : ControlCommand

  data class Dismiss(override val thread: ThreadId, val request: RuntimeRequestId) : ControlCommand

  /** Lets the thread's held queue start again. */
  data class ResumeQueue(override val thread: ThreadId) : ControlCommand

  /** Takes [run] out of the queue before it starts. */
  data class CancelQueued(override val thread: ThreadId, val run: RunId) : ControlCommand

  /** Sends the queued [run] on now: to the agent working in [into], or as the next turn when null. */
  data class SendQueued(override val thread: ThreadId, val run: RunId, val into: RunId?) : ControlCommand

  /** Puts the queued [run] in front of [before], or last when null. */
  data class MoveQueued(override val thread: ThreadId, val run: RunId, val before: RunId?) : ControlCommand

  /** Rewrites the queued [run]'s message. [attachments] are all it keeps; null leaves them as they are. */
  data class EditQueued(override val thread: ThreadId, val run: RunId, val text: String, val attachments: List<AttachmentRef>?) : ControlCommand
}

internal data class ControlKey(val thread: ThreadId, val on: On, val target: String) {
  enum class On { Run, Request, Queue, QueuedRun }

  val freedWhenSettled: Boolean
    get() = on == On.Queue || on == On.QueuedRun

  companion object {
    fun of(command: ControlCommand): ControlKey =
      when (command) {
        is ControlCommand.Stop -> ControlKey(command.thread, On.Run, command.run.value)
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
          if (command.attachments != null) {
            append(",\"attachments\":")
            appendAttachments(command.attachments)
          }
        }
    }

  internal fun readControl(payload: String, commandId: String): ControlCommand? {
    val r = JsonReader(payload)
    val parsed =
      try {
        if (!r.isObject()) return null
        val members = LinkedHashMap<String, String>()
        var type: String? = null
        var cmdId: String? = null
        var threadId: String? = null
        var runId: String? = null
        var holdQueue: Boolean? = null
        var requestId: String? = null
        var decisionWire: String? = null
        var feedback: String? = null
        var hasFeedback = false
        var answers: Map<String, AnswerValue>? = null
        var hasAnswers = false
        var queuedRunId: String? = null
        var targetRunId: String? = null
        var beforeRunId: String? = null
        var text: String? = null
        var attachments: List<AttachmentRef>? = null
        r.beginObject()
        while (true) {
          val key = r.nextKeyString() ?: break
          when (key) {
            "type" -> {
              if (!r.isString()) return null
              type = r.readString()
              members[key] = ""
            }
            "commandId" -> {
              if (!r.isString()) return null
              cmdId = r.readString()
              members[key] = ""
            }
            "threadId" -> {
              if (!r.isString()) return null
              threadId = r.readString()
              members[key] = ""
            }
            "runId" -> {
              if (!r.isString()) return null
              runId = r.readString()
              members[key] = ""
            }
            "queuedRunId", "targetRunId", "text" -> {
              if (!r.isString()) return null
              val value = r.readString()
              when (key) {
                "queuedRunId" -> queuedRunId = value
                "targetRunId" -> targetRunId = value
                else -> text = value
              }
              members[key] = ""
            }
            "beforeRunId" -> {
              if (!r.readNull()) {
                if (!r.isString()) return null
                beforeRunId = r.readString()
              }
              members[key] = ""
            }
            "attachments" -> {
              if (!r.isArray()) return null
              attachments = readAttachments(r)
              members[key] = ""
            }
            "holdQueue" -> {
              if (!r.isBoolean()) return null
              holdQueue = r.readBoolean()
              members[key] = ""
            }
            "requestId" -> {
              if (!r.isString()) return null
              requestId = r.readString()
              members[key] = ""
            }
            "decision" -> {
              if (!r.isString()) return null
              decisionWire = r.readString()
              members[key] = ""
            }
            "feedback" -> {
              if (!r.isString()) return null
              feedback = r.readString()
              hasFeedback = true
              members[key] = ""
            }
            "answers" -> {
              hasAnswers = true
              if (!r.isObject()) return null
              val map = LinkedHashMap<String, AnswerValue>()
              r.beginObject()
              while (true) {
                val ak = r.nextKeyString() ?: break
                map[ak] = readAnswerValue(r) ?: return null
              }
              answers = map
              members[key] = ""
            }
            else -> return null
          }
        }
        r.expectEnd()
        if (cmdId != commandId) return null
        val thread = threadId?.let(::ThreadId) ?: return null
        when (type) {
          "run.interrupt" -> {
            if (members.size != 5 || runId == null || holdQueue != true) return null
            ControlCommand.Stop(thread, RunId(runId))
          }
          "thread.user-input.dismiss" -> {
            if (members.size != 4 || requestId == null) return null
            ControlCommand.Dismiss(thread, RuntimeRequestId(requestId))
          }
          "queue.resume" -> {
            if (members.size != 3) return null
            ControlCommand.ResumeQueue(thread)
          }
          "queued-run.cancel" -> {
            if (members.size != 4 || runId == null) return null
            ControlCommand.CancelQueued(thread, RunId(runId))
          }
          "queued-run.start" -> {
            if (members.size != 4 || runId == null) return null
            ControlCommand.SendQueued(thread, RunId(runId), null)
          }
          "queued-message.promote-to-steer" -> {
            if (members.size != 5) return null
            ControlCommand.SendQueued(thread, RunId(queuedRunId ?: return null), RunId(targetRunId ?: return null))
          }
          "queued-run.reorder" -> {
            if (members.size != 5 || runId == null || "beforeRunId" !in members) return null
            ControlCommand.MoveQueued(thread, RunId(runId), beforeRunId?.let(::RunId))
          }
          "queued-run.edit" -> {
            if (members.size != (if (attachments == null) 5 else 6) || runId == null) return null
            ControlCommand.EditQueued(thread, RunId(runId), text?.takeIf { it.isNotBlank() } ?: return null, attachments)
          }
          "runtime-request.respond" -> {
            val req = requestId?.let(::RuntimeRequestId) ?: return null
            if (hasAnswers) {
              val ans = answers ?: return null
              if (members.size != 5) return null
              for (v in ans.values) if (v is AnswerValue.Multi && v.values.size != v.values.distinct().size) return null
              ControlCommand.Answer(thread, req, ans)
            } else {
              val decision = ApprovalDecision.entries.firstOrNull { it.wire == decisionWire } ?: return null
              val expectedSize = if (hasFeedback) 6 else 5
              if (members.size != expectedSize) return null
              if (hasFeedback && feedback.isNullOrBlank()) return null
              ControlCommand.Respond(thread, req, decision, feedback)
            }
          }
          else -> null
        }
      } catch (_: WireFault) {
        null
      }
    return parsed
  }

  private fun readAnswerValue(r: JsonReader): AnswerValue? {
    return when {
      r.isString() -> AnswerValue.Single(r.readString())
      r.isArray() -> {
        val list = ArrayList<String>()
        r.beginArray()
        while (r.nextElement()) {
          if (!r.isString()) return null
          list.add(r.readString())
        }
        AnswerValue.Multi(list)
      }
      else -> null
    }
  }

  internal fun shown(command: MessageCommand, messageId: String, createdAtMs: Long): MessageShown {
    val target =
      when (val mode = command.mode) {
        SendMode.Auto -> SendTarget.Auto
        SendMode.Queue -> SendTarget.Queue
        SendMode.SteerNow -> SendTarget.Now
        is SendMode.Steer -> SendTarget.Steer(mode.run)
        is SendMode.Restart -> SendTarget.Restart(mode.run)
      }
    return MessageShown(MessageId(messageId), command.text, command.attachments.mapIndexed { index, it -> AttachmentChip(it.id, it.name, it.mimeType, it.type == IMAGE, it.sizeBytes, index) }, target, createdAtMs)
  }

  internal fun readMessage(payload: String, createdAtMs: Long): MessageShown? =
    readMessageInternal(payload, createdAtMs, expectedThread = null, expectedCommandId = null, expectedMessageId = null)

  internal fun readMessage(payload: String, createdAtMs: Long, thread: ThreadId, commandId: String, messageId: String): MessageShown? =
    readMessageInternal(payload, createdAtMs, thread.value, commandId, messageId)

  private fun readMessageInternal(payload: String, createdAtMs: Long, expectedThread: String?, expectedCommandId: String?, expectedMessageId: String?): MessageShown? {
    val r = JsonReader(payload)
    return try {
      if (!r.isObject()) return null
      var type: String? = null
      var threadId: String? = null
      var commandId: String? = null
      var messageId: String? = null
      var text: String? = null
      var attachments: List<AttachmentChip> = emptyList()
      var hasDispatchMode = false
      var modeType: String? = null
      var modeTargetRun: String? = null
      var modeKeyCount = 0
      var deliveryIntent: String? = null
      var hasDeliveryIntent = false
      var explicitQueue: Boolean? = null
      var hasExplicitQueue = false
      r.beginObject()
      while (true) {
        val key = r.nextKey(MessageWireKeys)
        if (key == JsonReader.END) break
        when (key) {
          MessageWireKeys.type -> type = if (r.isString()) r.readString() else null.also { r.skipValue() }
          MessageWireKeys.threadId -> threadId = if (r.isString()) r.readString() else null.also { r.skipValue() }
          MessageWireKeys.commandId -> commandId = if (r.isString()) r.readString() else null.also { r.skipValue() }
          MessageWireKeys.messageId -> messageId = if (r.isString()) r.readString() else null.also { r.skipValue() }
          MessageWireKeys.text -> text = if (r.isString()) r.readString() else null.also { r.skipValue() }
          MessageWireKeys.attachments -> {
            if (!r.isArray()) return null
            val list = ArrayList<AttachmentChip>()
            r.beginArray()
            while (r.nextElement()) list.add(readAttachmentChip(r, list.size) ?: return null)
            attachments = list
          }
          MessageWireKeys.dispatchMode -> {
            if (!r.isObject()) return null
            hasDispatchMode = true
            modeKeyCount = 0
            r.beginObject()
            while (true) {
              val mk = r.nextKeyString() ?: break
              modeKeyCount++
              when (mk) {
                "type" -> modeType = if (r.isString()) r.readString() else null.also { r.skipValue() }
                "targetRunId" -> modeTargetRun = if (r.isString()) r.readString() else null.also { r.skipValue() }
                else -> r.skipValue()
              }
            }
          }
          MessageWireKeys.deliveryIntent -> {
            hasDeliveryIntent = true
            deliveryIntent = if (r.isString()) r.readString() else null.also { r.skipValue() }
          }
          MessageWireKeys.explicitQueue -> {
            hasExplicitQueue = true
            explicitQueue = if (r.isBoolean()) r.readBoolean() else null.also { r.skipValue() }
          }
          else -> r.skipValue()
        }
      }
      r.expectEnd()
      if (type != "message.dispatch") return null
      if (threadId == null || commandId == null || messageId == null) return null
      if (expectedThread != null && threadId != expectedThread) return null
      if (expectedCommandId != null && commandId != expectedCommandId) return null
      if (expectedMessageId != null && messageId != expectedMessageId) return null
      val validText = text?.takeIf { it.isNotBlank() || attachments.isNotEmpty() } ?: return null
      if (!hasDispatchMode) return null
      val run = modeTargetRun?.let(::RunId)
      if (modeKeyCount != (if (run == null) 1 else 2)) return null
      val target =
        when (modeType) {
          "start_immediately" ->
            when {
              run != null || hasExplicitQueue || !hasDeliveryIntent -> return null
              deliveryIntent == "auto" -> SendTarget.Auto
              deliveryIntent == "steer" -> SendTarget.Now
              else -> return null
            }
          "queue_after_active" -> if (run == null && !hasDeliveryIntent && hasExplicitQueue && explicitQueue == true) SendTarget.Queue else return null
          "steer_active" -> if (run != null && !hasDeliveryIntent && !hasExplicitQueue) SendTarget.Steer(run) else return null
          "restart_active" -> if (run != null && !hasDeliveryIntent && !hasExplicitQueue) SendTarget.Restart(run) else return null
          else -> return null
        }
      MessageShown(MessageId(messageId), validText, attachments, target, createdAtMs)
    } catch (_: WireFault) {
      null
    }
  }

  private fun readAttachmentChip(r: JsonReader, at: Int): AttachmentChip? {
    if (!r.isObject()) return null
    var type: String? = null
    var id: String? = null
    var name: String? = null
    var mimeType: String? = null
    var sizeBytes: Long? = null
    r.beginObject()
    while (true) {
      val key = r.nextKey(AttachmentKeys)
      if (key == JsonReader.END) break
      when (key) {
        AttachmentKeys.type -> type = if (r.isString()) r.readString() else null.also { r.skipValue() }
        AttachmentKeys.id -> id = if (r.isString()) r.readString() else null.also { r.skipValue() }
        AttachmentKeys.name -> name = if (r.isString()) r.readString() else null.also { r.skipValue() }
        AttachmentKeys.mimeType -> mimeType = if (r.isString()) r.readString() else null.also { r.skipValue() }
        AttachmentKeys.sizeBytes -> sizeBytes = r.readWholeOrNull()
        else -> r.skipValue()
      }
    }
    if (sizeBytes == null || type == null || id == null || name == null || mimeType == null) return null
    return AttachmentChip(id, name, mimeType, type == IMAGE, sizeBytes, at)
  }

  internal fun targetRun(payload: String): RunId? {
    val r = JsonReader(payload)
    return try {
      if (!r.isObject()) return null
      var runId: String? = null
      r.beginObject()
      while (true) {
        val key = r.nextKey(TargetRunRootKeys)
        if (key == JsonReader.END) break
        if (key == TargetRunRootKeys.dispatchMode && r.isObject()) {
          r.beginObject()
          while (true) {
            val mk = r.nextKey(TargetRunModeKeys)
            if (mk == JsonReader.END) break
            if (mk == TargetRunModeKeys.targetRunId && r.isString()) runId = r.readString() else r.skipValue()
          }
        } else {
          r.skipValue()
        }
      }
      runId?.let(::RunId)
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

private object AttachmentKeys : KeyTable("attachment") {
  val type = key("type")
  val id = key("id")
  val name = key("name")
  val mimeType = key("mimeType")
  val sizeBytes = key("sizeBytes")
}

private object TargetRunRootKeys : KeyTable("messageCommand") {
  val dispatchMode = key("dispatchMode")
}

private object TargetRunModeKeys : KeyTable("dispatchMode") {
  val targetRunId = key("targetRunId")
}
