package dev.deepu.fast.app.schedules

import dev.deepu.fast.app.settings.EditorPage

import dev.deepu.fast.app.review.ToolHeader
import dev.deepu.fast.app.review.ToolButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.schedules.*
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.FormatStyle

private val scheduleLabels = listOf("Once", "Interval", "Cron")
private val days = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

private data class Editor(val owner: Owner, val task: ScheduledTask? = null)
private data class RunReview(val owner: Owner, val id: String, val check: RunCheck)
private data class TaskRow(val page: HostPage<TaskList>, val task: ScheduledTask)

private fun runTotal(count: Long?) = when (count) {
  null -> "Unknown run count"
  1L -> "1 run"
  else -> "$count runs"
}

private fun String.localTime() = try {
  OffsetDateTime.parse(this).atZoneSameInstant(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
} catch (_: DateTimeParseException) {
  this
}

private fun Schedule.label(zone: String?) = when (this) {
  is Schedule.Once -> "Once · " + runAt.localTime()
  is Schedule.Interval -> when {
    everyMs < 60000 -> "Every minute"
    everyMs % 3600000 == 0L -> "Every " + (everyMs / 3600000) + " hr"
    everyMs % 60000 == 0L -> "Every " + (everyMs / 60000) + " min"
    else -> "Every " + (everyMs / 1000.0) + " sec"
  }
  is Schedule.Fixed -> {
    val repeat = if (weekdays.isEmpty() || weekdays.size == 7) "Daily" else weekdays.joinToString(", ") { days[it] }
    "$repeat · $time " + (zone ?: "host time")
  }
  Schedule.Webhook -> "Webhook"
}

@Composable
fun ScheduledTasksScreen(store: SchedulesStore, onBack: (() -> Unit)? = null, modifier: Modifier = Modifier.navigationBarsPadding()) {
  LifecycleStartEffect(store) {
    store.open()
    onStopOrDispose { store.exit() }
  }
  val pages by store.state.collectAsStateWithLifecycle()
  var editor by remember(store) { mutableStateOf<Editor?>(null) }
  var deleting by remember(store) { mutableStateOf<Editor?>(null) }
  var checking by remember(store) { mutableStateOf<RunReview?>(null) }
  val rows = remember(pages) {
    pages.values.flatMap { page -> page.data?.tasks.orEmpty().map { TaskRow(page, it) } }
      .sortedWith(compareByDescending<TaskRow> { it.task.draft.enabled }.thenBy { it.task.nextRunAt ?: "~" })
  }
  val writable = pages.values.filter { it.writable }
  Column(modifier.fillMaxSize().background(Fast.colors.screen)) {
    ToolHeader("Scheduled tasks", null, onBack, actionCount = 2, overlay = true) {
      ToolButton(Glyphs.Refresh, "Refresh", store::refresh)
      ToolButton(Glyphs.Plus, "New task", { writable.firstOrNull()?.let { editor = Editor(it.host.owner) } }, enabled = writable.isNotEmpty())
    }
    val top = dev.deepu.fast.app.ui.appBarTop() + dev.deepu.fast.app.design.FastGeometry.threadHeader
    val bottom = dev.deepu.fast.app.ui.LocalDockPadding.current
    LazyColumn(contentPadding = PaddingValues(16.dp, top + 16.dp, 16.dp, bottom + 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      hostStatus(pages.values, rows.isEmpty(), "No scheduled tasks yet.")
      items(rows, key = { row ->
        val owner = row.page.host.owner
        owner.gen.toString() + "/" + owner.env.value.length + "/" + owner.env.value + row.task.id
      }, contentType = { "task" }) { (page, task) ->
        val host = page.host
        val draft = task.draft
        val active = page.writable && task.blocked == null
        GroupedCard {
          Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Txt(host.label + " · " + (host.projects[draft.project] ?: "Project"), Fast.type.label, Fast.colors.foregroundMuted, maxLines = 1)
                Txt(draft.title, Fast.type.bodyBold, Fast.colors.foreground, maxLines = 2)
              }
              FastSwitch(draft.enabled, { store.enabled(host.owner, task.id, it) },
                Modifier.semantics { contentDescription = (if (draft.enabled) "Pause " else "Resume ") + draft.title }, enabled = active)
            }
            Txt(draft.prompt, Fast.type.footnote, Fast.colors.foregroundMuted, maxLines = 2)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              Icon(Glyphs.Clock, Fast.colors.primaryText, 16.dp)
              Txt(draft.schedule.label(page.data?.timeZone), Fast.type.footnoteMedium, Fast.colors.foreground)
            }
            val next = task.nextRunAt
            val label = when {
              !draft.enabled -> "Paused"
              next != null -> "Next · " + next.localTime()
              draft.schedule == Schedule.Webhook -> "Waiting for delivery"
              else -> "No upcoming run"
            }
            Txt(label + if (task.lastStatus == "never") "" else " · " + task.lastStatus, Fast.type.label, Fast.colors.foregroundMuted)
            Warning(task.blocked)
            Spacer(Modifier.height(2.dp))
          }
          GroupedDivider()
          Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            if (draft.schedule != Schedule.Webhook) {
              Action("Run now", Modifier.weight(1f), active && task.lastStatus != "running" && task.lastStatus != "queued") {
                store.runNow(host.owner, task.id)?.let { checking = RunReview(host.owner, task.id, it) }
              }
            }
            Action("Edit", Modifier.weight(1f), page.writable && draft.schedule != Schedule.Webhook) { editor = Editor(host.owner, task) }
            Action("Delete", Modifier.weight(1f), page.writable, danger = true) { deleting = Editor(host.owner, task) }
          }
        }
      }
    }
  }
  checking?.let { (owner, id, prior) ->
    val page = pages[owner]
    val current = page?.data?.tasks?.find { it.id == id }
    FormSheet("Check the previous run", { checking = null }) {
      when {
        page == null || !page.host.online -> Warning("Reconnect to check this task.")
        page.loading -> SteppedShimmer("Checking task…", Fast.type.footnote)
        page.problem != null -> Warning(page.problem)
        current == null -> Warning("Task no longer listed.")
        current.runCount == null -> Warning("Run history unavailable. Refresh before retrying.")
        else -> {
          Txt("The host didn’t confirm “${current.draft.title}”. Check its history before retrying to avoid starting it twice.",
            Fast.type.body, Fast.colors.foreground)
          Txt("Before · ${runTotal(prior.count)} · ${prior.status}", Fast.type.footnote, Fast.colors.foregroundMuted)
          Txt("Now · ${runTotal(current.runCount)} · ${current.lastStatus}", Fast.type.footnoteMedium, Fast.colors.foreground)
          current.lastRunAt?.let { Txt("Last run · ${it.localTime()}", Fast.type.footnote, Fast.colors.foreground) }
          if (current.runCount != prior.count || current.lastRunAt != prior.lastRunAt || current.lastStatus != prior.status) {
            Warning("Run history has changed. The previous request may have started this task.")
          }
          FastButton("I’ve checked the run", ButtonTone.Secondary, {
            store.acknowledge(owner, id, prior)
            checking = null
          }, Modifier.fillMaxWidth(), page.writable)
        }
      }
    }
  }
  editor?.let { edit ->
    pages[edit.owner]?.let { page ->
      TaskEditor(store, page, edit.task, writable.map { it.host }, { editor = Editor(it.owner) }) { editor = null }
    }
  }
  deleting?.let { item ->
    val page = pages[item.owner] ?: return@let
    val task = item.task ?: return@let
    FormSheet("Delete task?", { deleting = null }) {
      Txt("“" + task.draft.title + "” will no longer run on " + page.host.label + ".", Fast.type.body, Fast.colors.foreground)
      Warning(page.actionError)
      FastButton("Delete task", ButtonTone.Danger, { store.delete(item.owner, task.id) { deleting = null } },
        Modifier.fillMaxWidth().heightIn(min = 48.dp), page.writable)
    }
  }
}

@Composable
private fun <T> Picker(label: String, value: String, options: List<T>, name: (T) -> String, choose: (T) -> Unit) {
  var expanded by remember { mutableStateOf(false) }
  Box {
    GroupedRow(label, subtitle = value, onClick = { expanded = true })
    FastMenu(expanded, { expanded = false }) {
      options.forEach { option ->
        FastMenuItem(name(option), selected = name(option) == value) {
          expanded = false
          choose(option)
        }
      }
    }
  }
}

@Composable
private fun TaskEditor(
  store: SchedulesStore,
  page: HostPage<TaskList>,
  task: ScheduledTask?,
  hosts: List<ScheduleHost>,
  changeHost: (ScheduleHost) -> Unit,
  close: () -> Unit,
) {
  val host = page.host
  val saved = task?.draft
  val schedule = saved?.schedule
  var title by remember { mutableStateOf(saved?.title.orEmpty()) }
  var prompt by remember { mutableStateOf(saved?.prompt.orEmpty()) }
  var mode by remember { mutableIntStateOf(when (schedule) { is Schedule.Once -> 0; is Schedule.Fixed -> 2; else -> 1 }) }
  var once by remember { mutableStateOf((schedule as? Schedule.Once)?.runAt.orEmpty()) }
  val interval = (schedule as? Schedule.Interval)?.everyMs?.coerceAtLeast(60000) ?: 3600000L
  var minutes by remember { mutableStateOf((interval / 60000).toString()) }
  var cron by remember { mutableStateOf((schedule as? Schedule.Fixed)?.cron ?: "0 9 * * 1-5") }
  var project by remember(host.owner) { mutableStateOf(saved?.project ?: host.projects.keys.firstOrNull()) }
  val current = page.data?.tasks?.find { it.id == task?.id }
  val bound = current?.threadId != null && current.draft.project == project
  val models = remember(host, project) { host.models(project) }
  var model by remember(host.owner, project) { mutableStateOf(saved?.takeIf { it.project == project }?.model) }
  val selection = model ?: remember(host, project) { host.defaultModel(project) }
  val permissions = remember(host, project, selection) { host.permissions(project, selection) }
  var permission by remember(host.owner, project, selection?.instanceId) {
    mutableStateOf(saved?.takeIf { it.project == project && it.model.instanceId == selection?.instanceId }?.runtimeMode)
  }
  val access = if (permission == null) permissions.default else permissions.modes.find { it.taskWire == permission }
  var branch by remember(host.owner, project) { mutableStateOf(saved?.takeIf { it.project == project }?.branch.orEmpty()) }
  var fromOrigin by remember(host.owner, project) { mutableStateOf(saved?.startFromOrigin ?: true) }
  val branches by produceState(emptyList<String>(), host.owner, host.connection, project, bound) {
    value = emptyList()
    if (!bound) project?.let { value = store.branches(host.owner, it) }
  }
  val timing = when (mode) {
    0 -> once.trim().takeIf(::validRunAt)?.let { Schedule.Once(it) }
    1 -> minutes.trim().toLongOrNull()?.takeIf { it in 1..150119987579L }?.let {
      Schedule.Interval(if (it == interval / 60000) interval else it * 60000)
    }
    else -> parseCron(cron)
  }
  val projectId = project
  val ready = page.writable && title.isNotBlank() && prompt.isNotBlank() && timing != null &&
    projectId != null && selection != null && (bound || access != null) && (task == null || current != null)
  EditorPage(if (task == null) "New task" else "Edit task", close) {
    Input("Title", title) { title = it }
    Input("Prompt", prompt, false) { prompt = it }
    Segments(scheduleLabels, mode) { mode = it }
    when (mode) {
      0 -> {
        Input("Run at", once) { once = it }
        Txt("Include a time zone, e.g. 2027-05-10T09:30+05:30", Fast.type.label, Fast.colors.foregroundMuted)
      }
      1 -> Input("Every (minutes)", minutes) { minutes = it }
      else -> {
        Input("Cron", cron) { cron = it }
        Txt("Minute, hour, * * and weekdays in " + (page.data?.timeZone ?: "host time") + ". Example: 0 9 * * 1-5",
          Fast.type.label, Fast.colors.foregroundMuted)
      }
    }
    if (timing == null) Warning(when (mode) {
      0 -> "Enter a valid date and time with an offset."
      1 -> "Enter a whole number of minutes, at least 1."
      else -> "Choose one time daily or on specific weekdays."
    }) else Txt(timing.label(page.data?.timeZone), Fast.type.footnoteMedium, Fast.colors.primaryText)
    GroupedCard {
      if (task == null && hosts.size > 1) Picker("Host", host.label, hosts, { it.label }, changeHost)
      else GroupedRow("Host", subtitle = host.label)
      GroupedDivider()
      Picker("Project", host.projects[projectId] ?: projectId?.value ?: "Select project",
        host.projects.keys.toList(), { host.projects.getValue(it) }) { project = it }
      GroupedDivider()
      if (bound) {
        GroupedRow("Linked thread", subtitle = "The thread controls the model, permissions and workspace.")
      } else {
        fun modelName(item: ModelSelection) = item.model + " · " + item.instanceId
        Picker("Model", selection?.let(::modelName) ?: "Select model", models, ::modelName) { model = it }
        GroupedDivider()
        if (permissions.modes.isEmpty()) {
          GroupedRow("Permissions", subtitle = "No permission levels available for this model.")
        } else {
          Picker("Permissions", access?.let(Words::access) ?: "Choose permissions", permissions.modes, Words::access) {
            permission = it.taskWire
          }
        }
        if (branches.isNotEmpty()) {
          GroupedDivider()
          Picker("Branch", branch.ifBlank { "Project checkout" }, branches, { it }) { branch = it }
        }
      }
    }
    if (!bound) {
      if (current?.threadId != null) Warning("Changing projects unlinks the current thread.")
      Input("Base branch", branch) { branch = it }
      if (branch.isBlank()) {
        Txt("Leave blank to use the saved checkout or project root.", Fast.type.label, Fast.colors.foregroundMuted)
      } else {
        GroupedRow("Start worktree from origin", trailing = { FastSwitch(fromOrigin, { fromOrigin = it }) })
      }
    }
    if (task != null && current == null) Warning("This task is no longer available.")
    Warning(page.actionError ?: page.problem)
    FastButton(if (task == null) "Create task" else "Save changes", ButtonTone.Primary, {
      if (projectId != null && selection != null && timing != null) {
        val draft = (current?.draft ?: TaskDraft(title, prompt, projectId, selection, timing, branch)).copy(
          title = title, prompt = prompt, project = projectId, model = selection, schedule = timing,
          branch = branch, startFromOrigin = fromOrigin, runtimeMode = access?.taskWire,
        )
        store.save(host.owner, draft, current, close)
      }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), ready)
  }
}
