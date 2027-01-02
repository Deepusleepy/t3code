package dev.deepu.fast.app.schedules

import dev.deepu.fast.app.settings.PushedPage
import dev.deepu.fast.app.nav.LocalDestination
import dev.deepu.fast.app.nav.DeepLink
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.schedules.*

private val runLabels = listOf("Needs you", "Running", "All")

@Composable
fun WorkflowRunsScreen(store: WorkflowRunsStore, onBack: (() -> Unit)? = null) {
  LifecycleStartEffect(store) {
    store.open()
    onStopOrDispose { store.exit() }
  }
  val destination = LocalDestination.current
  val run = destination?.target as? DeepLink.WorkflowRun
  if (run != null) {
    val pages by store.state.collectAsStateWithLifecycle()
    val owner = pages.keys.find { it.env == run.environment }
    if (owner != null) LaunchedEffect(run, owner) {
      store.select(owner, run.runId)
      destination.consume()
    }
  }
  val state = remember(store) { ReviewState(ReviewPeer.Workflows) }
  ReviewSurface(ReviewPeer.Workflows, Modifier.navigationBarsPadding()) {
    WorkflowList(store, state, standalone = true, onBack)
  }
}

private val marker = Regex("""^(?:>\s*)*(?:[-*+]|\d+[.)])\s+""")

internal fun workflowSummary(text: String) = text.lineSequence().firstOrNull { it.isNotBlank() }
  ?.trim()?.replaceFirst(marker, "").orEmpty()

internal fun RunRow.kind() = if (run.status == "paused") "Paused" else run.workflow

internal data class AgentCounts(val live: Int, val total: Int)

internal fun RunDetail.agentCounts(): AgentCounts {
  val agents = steps.filter { it.kind == "agent" }.associateBy { it.referenceKey() }.values
  val unfinished = agents.count { it.status == "queued" || it.status == "running" }
  val live = when {
    run.status == "running" -> maxOf(1, unfinished)
    run.active -> unfinished
    else -> 0
  }
  return AgentCounts(live, maxOf(1, agents.size))
}

private fun WorkflowStep.referenceKey() = environment to (thread?.value ?: name)

@Composable
internal fun WorkflowList(store: WorkflowRunsStore, state: ReviewState, standalone: Boolean = false, back: (() -> Unit)? = null) {
  val pages by store.state.collectAsStateWithLifecycle()
  val selected by store.selected.collectAsStateWithLifecycle()
  val list = state.current
  if (standalone && back != null) BackHandler(enabled = selected == null && !list.searching, onBack = back)
  val tab = state.status ?: when {
    pages.values.any { it.data?.needsInput?.isNotEmpty() == true } -> RunFilter.NeedsInput
    pages.values.any { it.data?.runs?.any { run -> run.active } == true } -> RunFilter.Running
    else -> RunFilter.All
  }
  val scoped = remember(pages, list.computer) { pages.filterKeys { list.computer == null || it.env == list.computer } }
  val candidates = remember(scoped, tab) { scoped.rows(tab) }
  val kind = state.kind.takeIf { tab == RunFilter.NeedsInput }
  val rows = remember(candidates, list.query, kind) {
    val query = list.query.trim()
    candidates.filter { row ->
      (kind == null || row.kind() == kind) && with(row.run) {
        query.isEmpty() || listOfNotNull(title, workflow, detail, subject, progress, id).any { it.contains(query, true) }
      }
    }
  }
  val view = selected
  val page = pages[view?.owner]
  if (view != null && page != null) {
    val parents = remember(view.owner) { mutableStateListOf<String>() }
    val back = {
      if (parents.isEmpty()) store.dismiss() else store.select(view.owner, parents.removeAt(parents.lastIndex))
    }
    PushedPage(back) {
      key(view.owner, view.id) {
        RunTimeline(store, page, view, back) { child ->
          parents.add(view.id)
          store.select(view.owner, child)
        }
      }
    }
  } else {
    ReviewPage(state, store::refresh, switch = !standalone, back = back.takeIf { standalone }, filters = {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp).height(48.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
      Box(Modifier.weight(1f)) {
        ToolSegments(runLabels, tab.ordinal, Modifier.fillMaxWidth()) { list.update { state.status = RunFilter.entries[it] } }
      }
      var expanded by remember { mutableStateOf(false) }
      Box {
        val count = listOfNotNull(kind, list.computer).size
        val label = if (count == 0) "Filter workflows" else "Filter workflows, $count active"
        ToolButton(Glyphs.Filters, label, { expanded = true })
        if (count > 0) Txt(count.toString(), Fast.type.labelMedium, Fast.colors.primaryText, Modifier.align(Alignment.TopEnd))
        FastMenu(expanded, { expanded = false }) {
          if (count > 0) FastMenuItem("Reset filters") {
            list.update { state.kind = null; list.computer = null }
            expanded = false
          }
          if (tab == RunFilter.NeedsInput) {
            val kinds = candidates.groupingBy { it.kind() }.eachCount()
            FastMenuItem("All kinds · ${candidates.size}", kind == null) {
              list.update { state.kind = null }
              expanded = false
            }
            kinds.forEach { (name, number) ->
              FastMenuItem("$name · $number", kind == name) {
                list.update { state.kind = name }
                expanded = false
              }
            }
            GroupedDivider()
          }
          ComputerOptions(list, pages.values.associate { it.host.owner.env to it.host.label }) { expanded = false }
        }
      }
    }
    }) { top ->
    val loading = pages.isEmpty() || pages.values.any { it.loading }
    val scroll = if (rows.isEmpty() && loading) rememberLazyListState() else list.scroll
    val grouped = remember(rows) { rows.groupBy { it.owner } }
    val bottom = dev.deepu.fast.app.ui.LocalDockPadding.current
    LazyColumn(state = scroll, contentPadding = PaddingValues(start = 16.dp, top = top, end = 16.dp, bottom = bottom + 16.dp)) {
      hostStatus(scoped.values, rows.isEmpty(), if (list.query.isNotBlank() || kind != null) "No matching runs." else when (tab) {
        RunFilter.NeedsInput -> "No runs need your input."
        RunFilter.Running -> "Nothing is running."
        RunFilter.All -> "No workflow runs yet."
      })
      grouped.forEach { (owner, group) ->
        val host = scoped[owner] ?: return@forEach
        item("heading/$owner", "heading") {
          Txt(host.host.label, Fast.type.section, Fast.colors.foregroundMuted, Modifier.padding(start = 10.dp, top = 16.dp, bottom = 6.dp))
        }
        itemsIndexed(group, key = { _, row -> "run/$owner/${row.run.id}" }, contentType = { _, _ -> "run" }) { index, row ->
          val run = row.run
          val question = host.data?.questions?.firstOrNull { it.runId == run.id }
          val time = remember(run.updatedAt) { runCatching { ageLabel(java.time.Instant.parse(run.updatedAt).toEpochMilli()) }.getOrNull() }
          Box(Modifier.groupRow(index == 0, index == group.lastIndex, 0.dp)) {
            WorkflowRow(run.workflow, if (row.needsInput && run.status != "paused") "Needs you" else run.status.replaceFirstChar { it.uppercase() },
              run.title.ifBlank { run.workflow }, (question?.title ?: run.detail ?: run.progress)?.let(::workflowSummary), time, run.subject) {
              store.select(owner, run.id)
            }
          }
        }
      }
    }
    }
  }
}

@Composable
private fun RunTimeline(store: WorkflowRunsStore, page: HostPage<RunList>, view: RunView, back: () -> Unit, childRun: (String) -> Unit) {
  val detail = view.detail
  val live = page.data?.runs?.find { it.id == view.id }
  val run = live ?: detail?.run
  val questions = if (live == null) detail?.questions.orEmpty() else page.data?.questions.orEmpty().filter { it.runId == view.id }
  val children = (page.data?.runs.orEmpty().filter { it.parent == view.id } + detail?.children.orEmpty()).distinctBy { it.id }
  var answering by remember { mutableStateOf<Question?>(null) }
  var cancelling by remember { mutableStateOf(false) }
  val transcript by store.transcript.collectAsStateWithLifecycle()
  ToolHeader(run?.workflow ?: "Workflow", page.host.label, back) {
    ToolButton(Glyphs.Refresh, "Refresh", store::refresh)
  }
  LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    item("header", "header") {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (view.loading) SteppedShimmer("Loading steps…", Fast.type.footnoteMedium)
        Warning(view.problem ?: page.actionError ?: page.problem)
        if (run != null) {
          Txt(run.title, Fast.type.titleBold, Fast.colors.foreground)
          Txt(listOfNotNull(run.status.replaceFirstChar { it.uppercase() }, run.detail).joinToString(" · "),
            Fast.type.body, Fast.colors.foregroundMuted)
          if (detail != null) {
            val counts = detail.agentCounts()
            val label = if (counts.total == 1) "agent" else "agents"
            Txt("${counts.total} $label · ${counts.live} active", Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
          }
          if (run.retired) Warning("This workflow version is unavailable.")
        }
      }
    }
    items(questions, key = { "question/" + it.name }, contentType = { "question" }) { question ->
      GroupedCard {
        GroupedRow(question.title, subtitle = "Answer question", onClick = { answering = question })
      }
    }
    if (run?.active == true) item("actions", "actions") {
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (run.status == "paused" && !run.retired) {
          FastButton("Resume", ButtonTone.Primary, { store.resume(view) }, Modifier.heightIn(min = 48.dp), page.writable)
        }
        Action("Cancel run", enabled = page.writable, danger = true) { cancelling = true }
      }
    }
    items(children, key = { "child/" + it.id }, contentType = { "child" }) { child ->
      GroupedCard { GroupedRow(child.title, subtitle = child.status, onClick = { childRun(child.id) }) }
    }
    if (detail != null) {
      item("steps", "heading") { Txt("Steps", Fast.type.headlineBold, Fast.colors.foreground) }
      itemsIndexed(detail.steps, key = { index, step -> "step/$index/" + step.name }, contentType = { _, _ -> "step" }) { index, step ->
        GroupedCard {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(if (step.status == "completed") Glyphs.CheckCircle else Glyphs.Clock, Fast.colors.primaryText, 18.dp)
              Txt("${index + 1} · " + step.name, Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
            }
            Txt(listOfNotNull(step.kind, step.status, if (step.attempts > 1) "${step.attempts} attempts" else null).joinToString(" · "),
              Fast.type.footnote, Fast.colors.foregroundMuted)
            step.detail?.let { Txt(it, Fast.type.footnote, Fast.colors.foreground) }
            step.output?.let { Txt(it.take(8192), Fast.type.footnote, Fast.colors.foreground) }
            if (step.thread != null) Action("View transcript") { store.showTranscript(step) }
          }
        }
      }
    }
  }
  answering?.takeIf { it in questions }?.let { question ->
    var choice by remember(question) { mutableStateOf<AnswerChoice?>(null) }
    var reason by remember(question) { mutableStateOf("") }
    FormSheet("Answer question", { answering = null }) {
      Txt(question.title, Fast.type.bodyBold, Fast.colors.foreground)
      question.body?.let { Txt(it, Fast.type.body, Fast.colors.foreground) }
      GroupedCard {
        question.choices.forEach { option ->
          GroupedRow(option.value, Modifier.semantics {
            role = Role.RadioButton
            selected = option == choice
          }, subtitle = option.description, onClick = { choice = option }, trailing = {
            if (option == choice) Icon(Glyphs.Check, Fast.colors.primaryText, 20.dp)
          })
        }
      }
      val picked = choice
      if (question.choices.isEmpty()) Warning("No choices available.")
      Input(if (picked?.requireReason == true) "Rationale required" else "Rationale (optional)", reason, false) { reason = it }
      Warning(page.actionError)
      FastButton("Send answer", ButtonTone.Primary, {
        if (picked != null) store.answer(view, question, picked, reason) { answering = null }
      }, Modifier.fillMaxWidth().heightIn(min = 48.dp), page.writable && picked != null && (!picked.requireReason || reason.isNotBlank()))
    }
  }
  if (cancelling && run?.active == true) {
    FormSheet("Cancel workflow?", { cancelling = false }) {
      Txt("This stops “" + run.title + "” and its agents.", Fast.type.body, Fast.colors.foreground)
      Warning(page.actionError)
      FastButton("Cancel run and agents", ButtonTone.Danger, { store.cancel(view) { cancelling = false } },
        Modifier.fillMaxWidth().heightIn(min = 48.dp), page.writable)
    }
  }
  transcript?.let { log ->
    PushedPage(store::closeTranscript) {
      ToolHeader("Step transcript", null, store::closeTranscript)
      LazyColumn(reverseLayout = true, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (log.problem != null) item("error", "warning") { Warning(log.problem) }
        else if (log.lines.isEmpty()) item("empty", "empty") { Txt("No messages yet.", Fast.type.body, Fast.colors.foregroundMuted) }
        itemsIndexed(log.lines.asReversed(), key = { index, _ -> log.lines.lastIndex - index },
          contentType = { _, _ -> "message" }) { _, line ->
          Txt(line, Fast.type.body, Fast.colors.foreground)
        }
      }
    }
  }
}
