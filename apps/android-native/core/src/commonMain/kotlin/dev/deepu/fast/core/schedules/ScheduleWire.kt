package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.WireFault
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

internal const val MAX_FRAME = 4 * 1024 * 1024

internal class Fields(text: String) {
  private val values = mutableMapOf<String, String>()

  init {
    if (text.length > MAX_FRAME) throw WireFault("Response too large")
    with(JsonReader(text)) {
      beginObject()
      while (true) {
        val key = nextKeyString() ?: break
        if (values.size >= 256) fail("Too many fields")
        values[key] = readRaw()
      }
      expectEnd()
    }
  }

  fun raw(key: String) = values[key]?.takeUnless { it == "null" }
  fun text(key: String) = raw(key)?.takeIf { it.startsWith('"') }?.let { JsonReader(it).readString() }
  fun required(key: String) = text(key) ?: throw WireFault("Missing $key")
  fun obj(key: String) = raw(key)?.takeIf { it.startsWith('{') }?.let(::Fields)
  fun array(key: String, optional: Boolean = false): List<String> {
    val json = raw(key)
    if (optional && json?.startsWith('[') != true) return emptyList()
    val reader = JsonReader(json ?: throw WireFault("Missing $key"))
    reader.beginArray()
    return buildList {
      while (reader.nextElement()) {
        if (size >= 4096) reader.fail("Too many entries")
        add(reader.readRaw())
      }
    }
  }
}

internal fun json(vararg parts: Pair<String, String?>) =
  parts.filter { it.second != null }.joinToString(",", "{", "}") { quote(it.first) + ":" + it.second }

sealed interface Schedule {
  data class Once(val runAt: String) : Schedule
  data class Interval(val everyMs: Long) : Schedule
  data class Fixed(val time: String, val weekdays: List<Int> = emptyList()) : Schedule {
    val cron get() = "${time.substringAfter(':').toInt()} ${time.substringBefore(':').toInt()} * * " +
      weekdays.joinToString(",").ifEmpty { "*" }
  }
  data object Webhook : Schedule
}

private val cronSeparator = Regex("\\s+")
private val runAtPattern = Regex("""\d{4}-\d\d-\d\dT([01]\d|2[0-3]):[0-5]\d(:[0-5]\d(\.\d+)?)?(Z|[+-]\d\d:\d\d)""")
private val timePattern = Regex("""([01]?\d|2[0-3]):[0-5]\d""")

fun parseCron(expression: String): Schedule.Fixed? {
  val parts = expression.trim().split(cronSeparator)
  if (parts.size != 5 || parts[2] != "*" || parts[3] != "*") return null
  fun number(text: String, limit: Int) = text.takeIf { it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it in 0..limit }
  val minute = number(parts[0], 59) ?: return null
  val hour = number(parts[1], 23) ?: return null
  val days = mutableSetOf<Int>()
  if (parts[4] != "*") for (range in parts[4].split(',')) {
    val start = number(range.substringBefore('-'), 7) ?: return null
    val end = number(range.substringAfter('-'), 7) ?: return null
    if (start > end) return null
    for (day in start..end) days.add(day % 7)
  }
  return Schedule.Fixed(hour.toString().padStart(2, '0') + ":" + minute.toString().padStart(2, '0'), days.sorted())
}

@OptIn(ExperimentalTime::class)
fun validRunAt(value: String): Boolean {
  if (!runAtPattern.matches(value)) return false
  val complete = if (value[16] == ':') value else value.take(16) + ":00" + value.drop(16)
  return try {
    Instant.parse(complete).toString()[4] == '-'
  } catch (_: IllegalArgumentException) {
    false
  }
}

data class TaskDraft(
  val title: String,
  val prompt: String,
  val project: ProjectId,
  val model: ModelSelection,
  val schedule: Schedule,
  val branch: String,
  val enabled: Boolean = true,
  val runtimeMode: String? = null,
  val interactionMode: String = "default",
  val startFromOrigin: Boolean = true,
)

data class ScheduledTask(
  val id: String,
  val draft: TaskDraft,
  val nextRunAt: String?,
  val lastStatus: String,
  val blocked: String?,
  val threadId: String?,
  val updatedAt: String,
  internal val workspace: String,
  val runCount: Long? = null,
  val lastRunAt: String? = null,
)

data class TaskList(val tasks: List<ScheduledTask> = emptyList(), val timeZone: String? = null)

private fun Fields.schedule(): Schedule? = when (required("type")) {
  "once" -> Schedule.Once(required("runAt"))
  "interval" -> Schedule.Interval(raw("everyMs")?.toLongOrNull()?.takeIf { it > 0 } ?: throw WireFault("Invalid interval"))
  "fixed_time" -> {
    val time = required("timeOfDay")
    val days = array("weekdays", true).map { it.toIntOrNull()?.takeIf { day -> day in 0..6 } ?: throw WireFault("Invalid day") }
    if (!timePattern.matches(time)) throw WireFault("Invalid time")
    Schedule.Fixed(time, days)
  }
  "webhook" -> Schedule.Webhook
  else -> null
}

private fun task(text: String): ScheduledTask? = with(Fields(text)) {
  val schedule = obj("schedule")?.schedule() ?: return null
  val workspace = obj("workspaceStrategy") ?: throw WireFault("Missing workspace")
  val model = obj("modelSelection") ?: throw WireFault("Missing model")
  val draft = TaskDraft(
    required("title"), required("prompt"), ProjectId(required("projectId")),
    ModelSelection(model.text("instanceId") ?: model.required("provider"), model.required("model"), decodeOptions(model.raw("options"))),
    schedule, workspace.text("baseRef").orEmpty(), raw("enabled")?.toBooleanStrictOrNull() ?: throw WireFault("Missing enabled"),
    required("runtimeMode"), required("interactionMode"), workspace.raw("startFromOrigin") == "true",
  )
  val status = required("lastRunStatus")
  ScheduledTask(
    required("id"), draft, text("nextRunAt"), when {
      status != "succeeded" -> status
      raw("lastRunQueued") == "true" -> "queued"
      raw("lastRunInProgress") == "true" -> "running"
      else -> status
    }, text("blockedByPolicy"), text("threadId"), required("updatedAt"), checkNotNull(raw("workspaceStrategy")),
    raw("runCount")?.toLongOrNull()?.takeIf { it >= 0 }, text("lastRunAt"),
  )
}

internal fun taskList(text: String) = with(Fields(text)) {
  TaskList(array("tasks").mapNotNull(::task).distinctBy { it.id }, text("timeZone"))
}

internal fun taskReply(text: String) = task(Fields(text).raw("task") ?: throw WireFault("Missing task"))
  ?: throw WireFault("Unknown schedule")

private fun Schedule.encode() = when (this) {
  is Schedule.Once -> {
    require(validRunAt(runAt))
    json("type" to quote("once"), "runAt" to quote(runAt))
  }
  is Schedule.Interval -> {
    require(everyMs in 60000L..9007199254740991L)
    json("type" to quote("interval"), "everyMs" to everyMs.toString())
  }
  is Schedule.Fixed -> {
    require(timePattern.matches(time) && weekdays.all { it in 0..6 })
    json("type" to quote("fixed_time"), "timeOfDay" to quote(time), "weekdays" to weekdays.takeIf { it.isNotEmpty() }?.toString())
  }
  Schedule.Webhook -> error("Webhook editing is unavailable")
}

internal fun TaskDraft.upsert(original: ScheduledTask?): String {
  val provider = requireNotNull(model.instanceId)
  require(listOf(title, prompt, project.value, model.model, provider).none { it.isBlank() })
  val sameProject = original?.draft?.project == project
  val workspace = when {
    sameProject && original.draft.branch == branch && original.draft.startFromOrigin == startFromOrigin -> original.workspace
    branch.isBlank() -> json("type" to quote("root"))
    else -> json("type" to quote("worktree"), "baseRef" to quote(branch.trim()), "startFromOrigin" to startFromOrigin.toString())
  }
  return json(
    "id" to original?.id?.let(::quote), "requireExisting" to original?.let { "true" },
    "title" to quote(title.trim()), "prompt" to quote(prompt.trim()), "enabled" to enabled.toString(),
    "projectId" to quote(project.value), "schedule" to schedule.encode(), "workspaceStrategy" to workspace,
    "modelSelection" to json("instanceId" to quote(provider), "model" to quote(model.model), "options" to model.options?.encodeOptions()),
    "runtimeMode" to quote(requireNotNull(runtimeMode)), "interactionMode" to quote(interactionMode),
    "unbindThread" to "true".takeIf { original != null && !sameProject },
    "creationSource" to quote("mobile").takeIf { original == null },
  )
}
