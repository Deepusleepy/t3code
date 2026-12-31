package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault

enum class RunFilter { NeedsInput, Running, All }

data class WorkflowRun(
  val id: String,
  val workflow: String,
  val title: String,
  val status: String,
  val detail: String?,
  val updatedAt: String,
  val parent: String?,
  val retired: Boolean,
  val progress: String?,
  val subject: String?,
  internal val revision: Long = 0,
) {
  val active get() = when (status) {
    "running", "waiting", "paused" -> true
    else -> false
  }
}

data class AnswerChoice(val value: String, val description: String?, val requireReason: Boolean)
data class Question(
  val runId: String,
  val name: String,
  val askedAt: String,
  val title: String,
  val body: String?,
  val choices: List<AnswerChoice>,
)

data class WorkflowStep(
  val name: String,
  val kind: String,
  val status: String,
  val attempts: Int,
  val detail: String?,
  val output: String?,
  val thread: ThreadId?,
  val environment: EnvironmentId?,
) {
  fun reference(local: EnvironmentId) = thread?.let { ThreadRef(environment ?: local, it) }
}

data class RunDetail(val run: WorkflowRun, val steps: List<WorkflowStep>, val questions: List<Question>?, val children: List<WorkflowRun>)

data class RunList(
  val runs: List<WorkflowRun> = emptyList(),
  val questions: List<Question> = emptyList(),
  internal val revision: Long = 0,
) {
  val needsInput: Set<String> = buildSet {
    val parents = runs.associate { it.id to it.parent }
    fun mark(id: String) {
      var next: String? = id
      while (next != null && add(next)) next = parents[next]
    }
    questions.forEach { mark(it.runId) }
    runs.filter { it.status == "paused" }.forEach { mark(it.id) }
  }

  fun roots(filter: RunFilter): List<WorkflowRun> {
    val ids = runs.mapTo(mutableSetOf()) { it.id }
    return runs.filter { run ->
      run.parent !in ids && run.status != "skipped" && when (filter) {
        RunFilter.NeedsInput -> run.id in needsInput
        RunFilter.Running -> run.active && run.id !in needsInput
        RunFilter.All -> true
      }
    }
  }
}

private fun runRecord(text: String) = with(Fields(text)) {
  WorkflowRun(
    required("runId"), required("workflow"), required("title"), required("status"),
    text("detail"), required("updatedAt"), text("parentRunId"), raw("retired") == "true",
    obj("progress")?.obj("step")?.text("name"), obj("subject")?.text("title")?.ifBlank { null },
  )
}

private fun question(text: String) = with(Fields(text)) {
  val request = obj("request")
  val details = request?.array("choiceDetails", true).orEmpty().filter { it.startsWith('{') }
    .map(::Fields).associateBy { it.text("value") }
  val choices = request?.array("choices", true).orEmpty().filter { it.startsWith('"') }.map {
    val choice = JsonReader(it).readString()
    AnswerChoice(choice, details[choice]?.text("description"), details[choice]?.raw("requireReason") == "true")
  }
  Question(
    required("runId"), required("name"), required("askedAt"), request?.text("title")?.takeIf { it.isNotBlank() } ?: required("name"),
    request?.obj("data")?.text("body"), choices.distinctBy { it.value },
  )
}

internal fun runList(previous: RunList?, text: String): RunList = with(Fields(text)) {
  val runs = array("runs").map(::runRecord)
  val questions = array("questions").map(::question)
  if (raw("_tag") == null) {
    val snapshot = RunList(runs.distinctBy { it.id }, questions.distinctBy { it.runId to it.name }, previous?.revision ?: 0)
    return if (snapshot == previous) snapshot.copy(revision = snapshot.revision + 1) else snapshot
  }
  if (required("_tag") != "changed" || previous == null) throw WireFault("Expected a workflow snapshot")
  val removed = array("removed").mapTo(mutableSetOf()) { JsonReader(it).readString() }
  val closed = array("closed").mapTo(mutableSetOf()) {
    with(Fields(it)) { required("runId") to required("name") }
  }
  if (runs.isEmpty() && removed.isEmpty() && questions.isEmpty() && closed.isEmpty()) {
    return previous.copy(revision = previous.revision + 1)
  }
  val kept = previous.runs.filterNot { it.id in removed }.associateByTo(linkedMapOf()) { it.id }
  val open = previous.questions.filterNot { it.runId to it.name in closed }.associateByTo(linkedMapOf()) { it.runId to it.name }
  for (run in runs) kept[run.id] = run.copy(revision = (kept[run.id]?.revision ?: 0) + 1)
  questions.associateByTo(open) { it.runId to it.name }
  if (kept.size > 4096 || open.size > 4096) throw WireFault("Too many runs")
  RunList(kept.values.toList(), open.values.toList(), previous.revision)
}

internal fun runDetail(text: String) = with(Fields(text)) {
  val run = runRecord(raw("run") ?: throw WireFault("Missing run"))
  val steps = array("steps").map { step ->
    with(Fields(step)) {
      WorkflowStep(
        required("name"), required("kind"), required("status"), raw("attempts")?.toIntOrNull() ?: 1,
        text("detail"), text("said") ?: text("result") ?: raw("result"),
        text("threadId")?.let(::ThreadId), text("environmentId")?.let(::EnvironmentId),
      )
    }
  }
  RunDetail(run, steps, raw("questions")?.let { array("questions").map(::question).distinctBy { it.name } }, array("children", true).map(::runRecord))
}
