package dev.deepu.fast.core.feed

import dev.deepu.fast.core.RunId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class ItemStatus {
  Idle,
  Pending,
  Running,
  Waiting,
  Completed,
  Failed,
  Cancelled,
  Interrupted,
  Unknown;

  val isActive: Boolean
    get() = this == Pending || this == Running || this == Waiting

  companion object {
    fun parse(value: String?): ItemStatus =
      when (value) {
        "idle" -> Idle
        "pending" -> Pending
        "running" -> Running
        "waiting" -> Waiting
        "completed" -> Completed
        "failed" -> Failed
        "cancelled" -> Cancelled
        "interrupted" -> Interrupted
        else -> Unknown
      }
  }
}

data class ItemHeader(
  val id: String,
  val type: String,
  val runId: RunId?,
  val nodeId: String?,
  val providerTurnId: String?,
  val parentItemId: String?,
  val ordinal: Long,
  val status: ItemStatus,
  val title: String?,
  val startedAtMs: Long?,
  val updatedAtMs: Long?,
  val completedAtMs: Long?,
  val declined: Boolean,
) {
  val createdAtMs: Long?
    get() = startedAtMs ?: updatedAtMs
}

data class QuestionSpec(
  val id: String,
  val header: String?,
  val question: String,
  val options: List<QuestionOptionSpec>,
  val multiSelect: Boolean,
  val minSelections: Int,
  val required: Boolean,
  val allowCustomAnswer: Boolean,
  val initialAnswer: String?,
  val optional: Boolean,
)

data class QuestionOptionSpec(val label: String, val description: String?, val value: String?)

data class ApprovalOptionSpec(val decision: String, val label: String, val warning: String?)

sealed interface TurnItem {
  val header: ItemHeader

  data class Notification(
    override val header: ItemHeader,
    val sourceKind: String,
    val outcome: String?,
    val summary: String,
    val detail: String?,
  ) : TurnItem

  data class UserMessage(
    override val header: ItemHeader,
    val messageId: String,
    val text: String,
    val attachments: List<JsonObject>,
    val inputIntent: String,
    val createdBy: String?,
    val creationSource: String?,
    val freshContext: Boolean,
    val modelSwitchTo: String?,
  ) : TurnItem

  data class AssistantMessage(
    override val header: ItemHeader,
    val messageId: String,
    val text: String,
    val streaming: Boolean,
    val phase: String?,
    val asyncDelivery: Boolean,
    val attachmentCount: Int,
  ) : TurnItem

  data class Reasoning(override val header: ItemHeader, val text: String, val streaming: Boolean) : TurnItem

  data class ProposedPlan(
    override val header: ItemHeader,
    val planId: String,
    val markdown: String,
    val streaming: Boolean,
  ) : TurnItem

  data class TodoList(override val header: ItemHeader, val planId: String?, val stepCount: Int, val completedCount: Int) :
    TurnItem

  data class UserInputRequest(
    override val header: ItemHeader,
    val requestId: String,
    val questions: List<QuestionSpec>,
    val messageResponseMode: Boolean,
    val questionAnswer: JsonObject?,
  ) : TurnItem

  data class FileChange(
    override val header: ItemHeader,
    val fileName: String,
    val additions: Int?,
    val deletions: Int?,
    val paths: List<String>,
  ) : TurnItem

  data class CommandExecution(
    override val header: ItemHeader,
    val input: String,
    val exitCode: Int?,
    val outputIndicatesFailure: Boolean,
  ) : TurnItem

  data class FileSearch(override val header: ItemHeader, val pattern: String?) : TurnItem

  data class WebSearch(override val header: ItemHeader, val patterns: List<String>) : TurnItem

  data class ApprovalRequest(
    override val header: ItemHeader,
    val requestId: String,
    val requestKind: String,
    val prompt: String?,
    val reason: String?,
    val appName: String?,
    val options: List<ApprovalOptionSpec>?,
  ) : TurnItem

  data class Checkpoint(override val header: ItemHeader, val fileCount: Int) : TurnItem

  data class RunInterruptRequest(override val header: ItemHeader, val message: String?) : TurnItem

  data class RunInterruptResult(override val header: ItemHeader, val message: String?) : TurnItem

  data class SystemNotice(override val header: ItemHeader, val message: String, val level: String) : TurnItem

  data class Error(
    override val header: ItemHeader,
    val failureClass: String,
    val message: String,
    val code: String?,
  ) : TurnItem

  data class Compaction(override val header: ItemHeader, val beforeTokens: Long?, val afterTokens: Long?) : TurnItem

  data class Handoff(override val header: ItemHeader, val summary: String?) : TurnItem

  data class Fork(override val header: ItemHeader, val targetThreadId: String?) : TurnItem

  data class ThreadCreated(override val header: ItemHeader, val targetThreadId: String?) : TurnItem

  data class SecretRequest(override val header: ItemHeader, val label: String, val reason: String?) : TurnItem

  data class LinkRequest(override val header: ItemHeader, val reason: String?) : TurnItem

  data class FeedbackRequest(override val header: ItemHeader, val subject: String?) : TurnItem

  data class HandoffRequest(override val header: ItemHeader, val label: String?) : TurnItem

  data class Subagent(
    override val header: ItemHeader,
    val subagentId: String,
    val origin: String?,
    val providerInstanceId: String?,
    val childThreadId: String?,
    val prompt: String?,
    val progress: String?,
    val result: String?,
  ) : TurnItem

  data class DynamicTool(
    override val header: ItemHeader,
    val toolName: String?,
    val input: JsonElement?,
    val outputIndicatesFailure: Boolean,
  ) : TurnItem

  data class Unknown(override val header: ItemHeader) : TurnItem
}

object TurnItemDecoder {
  fun decode(item: JsonObject): TurnItem {
    val header = header(item)
    return when (header.type) {
      "notification" ->
        TurnItem.Notification(
          header,
          sourceKind = item.obj("source")?.str("kind") ?: "system",
          outcome = item.str("outcome"),
          summary = item.str("summary") ?: "",
          detail = item.str("detail"),
        )
      "user_message" ->
        TurnItem.UserMessage(
          header,
          messageId = item.str("messageId") ?: header.id,
          text = item.str("text") ?: "",
          attachments = item.objects("attachments"),
          inputIntent = item.str("inputIntent") ?: "turn_start",
          createdBy = item.str("createdBy"),
          creationSource = item.str("creationSource"),
          freshContext = item.bool("freshContext") == true,
          modelSwitchTo = item.obj("modelSwitch")?.obj("to")?.str("model"),
        )
      "assistant_message" ->
        TurnItem.AssistantMessage(
          header,
          messageId = item.str("messageId") ?: header.id,
          text = item.str("text") ?: "",
          streaming = item.bool("streaming") == true,
          phase = item.str("phase"),
          asyncDelivery = item.str("delivery") == "async",
          attachmentCount = (item["attachments"] as? JsonArray)?.size ?: 0,
        )
      "reasoning" -> TurnItem.Reasoning(header, item.str("text") ?: "", item.bool("streaming") == true)
      "proposed_plan" ->
        TurnItem.ProposedPlan(
          header,
          planId = item.str("planId") ?: header.id,
          markdown = item.str("markdown") ?: "",
          streaming = item.bool("streaming") == true,
        )
      "todo_list" -> {
        val steps = item.objects("steps")
        TurnItem.TodoList(header, item.str("planId"), steps.size, steps.count { it.str("status") == "completed" })
      }
      "user_input_request" ->
        TurnItem.UserInputRequest(
          header,
          requestId = item.str("requestId") ?: "",
          questions = item.objects("questions").map(::question),
          messageResponseMode = item.str("responseMode") == "message",
          questionAnswer = item.obj("questionAnswer"),
        )
      "file_change" -> {
        val fileName = item.str("fileName") ?: ""
        val paths = item.objects("changes").mapNotNull { it.str("path") }
        TurnItem.FileChange(
          header,
          fileName = fileName,
          additions = item.int("additions"),
          deletions = item.int("deletions"),
          paths = paths.ifEmpty { if (fileName.isEmpty()) emptyList() else listOf(fileName) },
        )
      }
      "command_execution" ->
        TurnItem.CommandExecution(
          header,
          input = item.str("input") ?: "",
          exitCode = item.int("exitCode"),
          outputIndicatesFailure = item.bool("outputIndicatesFailure") == true,
        )
      "file_search" -> TurnItem.FileSearch(header, item.str("pattern"))
      "web_search" -> TurnItem.WebSearch(header, item.strings("patterns"))
      "approval_request" ->
        TurnItem.ApprovalRequest(
          header,
          requestId = item.str("requestId") ?: "",
          requestKind = item.str("requestKind") ?: "command",
          prompt = item.str("prompt"),
          reason = item.str("reason"),
          appName = item.str("appName"),
          options =
            (item["options"] as? JsonArray)?.mapNotNull { element ->
              val option = element as? JsonObject ?: return@mapNotNull null
              val decision = option.str("decision") ?: return@mapNotNull null
              ApprovalOptionSpec(decision, option.str("label")?.trim()?.ifEmpty { null } ?: decision, option.str("warning")?.trim()?.ifEmpty { null })
            },
        )
      "checkpoint" ->
        TurnItem.Checkpoint(header, item.obj("filesTotal")?.int("count") ?: (item["files"] as? JsonArray)?.size ?: 0)
      "run_interrupt_request" -> TurnItem.RunInterruptRequest(header, item.str("message"))
      "run_interrupt_result" -> TurnItem.RunInterruptResult(header, item.str("message"))
      "system_notice" -> TurnItem.SystemNotice(header, item.str("message") ?: "", item.str("level") ?: "warning")
      "error" -> {
        val failure = item.obj("failure")
        TurnItem.Error(
          header,
          failureClass = failure?.str("class") ?: "unknown",
          message = failure?.str("message") ?: "",
          code = failure?.str("code"),
        )
      }
      "compaction" -> TurnItem.Compaction(header, item.long("beforeTokenCount"), item.long("afterTokenCount"))
      "handoff" -> TurnItem.Handoff(header, item.str("summary"))
      "fork" -> TurnItem.Fork(header, item.str("targetThreadId"))
      "thread_created" -> TurnItem.ThreadCreated(header, item.str("targetThreadId"))
      "secret_request" -> TurnItem.SecretRequest(header, item.str("label") ?: "Secret", item.str("reason"))
      "link_request" -> TurnItem.LinkRequest(header, item.str("reason"))
      "feedback_request" -> TurnItem.FeedbackRequest(header, item.obj("preview")?.str("subject"))
      "handoff_request" -> TurnItem.HandoffRequest(header, item.str("acceptedLabel") ?: item.str("label"))
      "subagent" ->
        TurnItem.Subagent(
          header,
          subagentId = item.str("subagentId") ?: header.id,
          origin = item.str("origin"),
          providerInstanceId = item.str("providerInstanceId"),
          childThreadId = item.str("childThreadId"),
          prompt = item.str("prompt"),
          progress = item.str("progress"),
          result = item.str("result"),
        )
      "dynamic_tool" ->
        TurnItem.DynamicTool(
          header,
          toolName = item.str("toolName"),
          input = item["input"]?.takeUnless { it is JsonNull },
          outputIndicatesFailure = item.bool("outputIndicatesFailure") == true,
        )
      else -> TurnItem.Unknown(header)
    }
  }

  private fun header(item: JsonObject): ItemHeader {
    val startedStr = item.str("startedAt")
    val updatedStr = item.str("updatedAt")
    val completedStr = item.str("completedAt")
    val startedAtMs = IsoInstant.parseEpochMs(startedStr)
    val updatedAtMs = if (updatedStr == startedStr) startedAtMs else IsoInstant.parseEpochMs(updatedStr)
    val completedAtMs =
      when {
        completedStr == null -> null
        completedStr == updatedStr -> updatedAtMs
        completedStr == startedStr -> startedAtMs
        else -> IsoInstant.parseEpochMs(completedStr)
      }
    return ItemHeader(
      id = item.str("id") ?: "",
      type = item.str("type") ?: "",
      runId = item.str("runId")?.let(::RunId),
      nodeId = item.str("nodeId"),
      providerTurnId = item.str("providerTurnId"),
      parentItemId = item.str("parentItemId"),
      ordinal = item.long("ordinal") ?: 0L,
      status = ItemStatus.parse(item.str("status")),
      title = item.str("title")?.trim()?.takeIf { it.isNotEmpty() },
      startedAtMs = startedAtMs,
      updatedAtMs = updatedAtMs,
      completedAtMs = completedAtMs,
      declined = item.str("toolNonExecutionKind") == "declined",
    )
  }

  private fun question(question: JsonObject) =
    QuestionSpec(
      id = question.str("id") ?: "",
      header = question.str("header"),
      question = question.str("question") ?: "",
      options =
        question.objects("options").map {
          QuestionOptionSpec(label = it.str("label") ?: "", description = it.str("description"), value = it.str("value"))
        },
      multiSelect = question.bool("multiSelect") == true,
      minSelections = question.int("minSelections") ?: 0,
      required = question.bool("required") == true,
      allowCustomAnswer = question.bool("allowCustomAnswer") != false,
      initialAnswer = question.str("initialAnswer"),
      optional = question.bool("required") == false,
    )
}

internal fun JsonObject.str(key: String): String? {
  val p = this[key] as? JsonPrimitive ?: return null
  return if (p.isString) p.content else null
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.bool(key: String): Boolean? {
  val p = this[key] as? JsonPrimitive ?: return null
  if (p.isString) return null
  return when (p.content) {
    "true" -> true
    "false" -> false
    else -> null
  }
}

internal fun JsonObject.long(key: String): Long? {
  val p = this[key] as? JsonPrimitive ?: return null
  if (p.isString || p is JsonNull) return null
  val content = p.content
  return parseFastLong(content) ?: content.toDoubleOrNull()?.toLong()
}

private fun parseFastLong(s: String): Long? {
  val len = s.length
  if (len == 0) return null
  if (len >= 19) return s.toLongOrNull()
  var i = 0
  val neg = s[0] == '-'
  if (neg) {
    if (len == 1) return null
    i = 1
  }
  var value = 0L
  while (i < len) {
    val d = s[i] - '0'
    if (d < 0 || d > 9) return null
    value = value * 10L + d
    i++
  }
  return if (neg) -value else value
}

internal fun JsonObject.int(key: String): Int? = long(key)?.toInt()

internal fun JsonObject.objects(key: String): List<JsonObject> {
  val arr = this[key] as? JsonArray ?: return emptyList()
  if (arr.isEmpty()) return emptyList()
  val out = ArrayList<JsonObject>(arr.size)
  for (index in arr.indices) {
    val el = arr[index]
    if (el is JsonObject) out.add(el)
  }
  return out
}

internal fun JsonObject.strings(key: String): List<String> {
  val arr = this[key] as? JsonArray ?: return emptyList()
  if (arr.isEmpty()) return emptyList()
  val out = ArrayList<String>(arr.size)
  for (index in arr.indices) {
    val p = arr[index] as? JsonPrimitive
    if (p != null && p.isString) out.add(p.content)
  }
  return out
}
