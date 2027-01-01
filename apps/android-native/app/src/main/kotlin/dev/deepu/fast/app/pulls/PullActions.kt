package dev.deepu.fast.app.pulls

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.projects.TextEntry
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*
import kotlinx.coroutines.CancellationException

typealias StartAgent = (ref: PullRequestRef, projectPath: String?, prompt: String) -> Unit

private const val MAX_PROMPT_LENGTH = 8_000

private val PullAction.title get() = when (this) {
  PullAction.Merge -> "Merge pull request"
  PullAction.Close -> "Close pull request"
  PullAction.Reopen -> "Reopen pull request"
  PullAction.Draft -> "Convert to draft"
  PullAction.Ready -> "Mark ready for review"
  PullAction.EnableAutoMerge -> "Enable auto-merge"
  PullAction.DisableAutoMerge -> "Disable auto-merge"
  PullAction.UpdateBranch -> "Update branch"
  PullAction.ApproveWorkflows -> "Approve workflows"
  PullAction.DeleteBranch -> "Delete source branch"
  PullAction.Revert -> "Create revert PR"
}

private val PullMethod.title get() = if (this == PullMethod.FastForward) "Fast-forward" else name

@Composable
internal fun PullActions(
  store: PullRequestsStore,
  view: PullRequestView,
  onStartAgent: StartAgent?,
) {
  val detail = view.detail ?: return
  val controls = view.controls
  val target = view.target
  val manage = controls.actions.isNotEmpty() || controls.labels || controls.reviewers
  if (!manage && onStartAgent == null) return
  var merge by remember(target) { mutableStateOf(false) }
  var managing by remember(target) { mutableStateOf(false) }
  var prompting by remember(view.ref) { mutableStateOf(false) }
  GroupedDivider()
  Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (PullAction.Merge in controls.actions && target != null) {
      MergeButton(PullMethod.Squash in controls.methods(PullAction.Merge), !view.writing && !view.needsRefresh) {
        merge = true
        managing = true
      }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (manage) FastButton("Manage PR", ButtonTone.Secondary, { managing = true },
        Modifier.weight(1f), !view.writing && !view.needsRefresh)
      if (onStartAgent != null) FastButton("Start agent", ButtonTone.Secondary, { prompting = true }, Modifier.weight(1f))
    }
  }
  if (managing && target != null) {
    ManagePull(store, view, target, merge) { managing = false; merge = false }
  }
  if (prompting && onStartAgent != null) {
    val entry = detail.entry
    var prompt by remember {
      mutableStateOf(("Review ${entry.ref.key.repository} #${entry.ref.key.number} (${entry.title}).\n${entry.url}\n" +
        "Compare ${entry.headBranch} against ${entry.baseBranch}. Flag bugs and missing tests.").take(MAX_PROMPT_LENGTH))
    }
    val close = { prompting = false }
    PullSheet(close) {
      Heading("Start agent")
      PullTextField("Prompt", prompt, { prompt = it.take(MAX_PROMPT_LENGTH) })
      SheetButton("Continue", {
        close()
        onStartAgent(view.ref, detail.workspaceRoot, prompt)
      }, enabled = prompt.isNotBlank())
      SheetButton("Cancel", close, ButtonTone.Secondary)
    }
  }
}

@Composable
private fun PullSheet(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  FastSheet(true, close) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
  }
}

@Composable
private fun ManagePull(store: PullRequestsStore, view: PullRequestView, target: PullTarget, merge: Boolean, close: () -> Unit) {
  var action by remember { mutableStateOf(if (merge) PullAction.Merge else null) }
  var reviewers by remember { mutableStateOf<Boolean?>(null) }
  var candidate by remember { mutableStateOf<PullCandidate?>(null) }
  val controls = view.controls
  val selected = action
  val change = candidate
  val picker = reviewers
  if (picker != null && change == null) {
    CandidateSheet(store, target, picker, { reviewers = null }) { candidate = it }
    return
  }
  PullSheet(close) {
    TargetSummary(target)
    when {
      selected != null -> {
        val methods = controls.methods(selected)
        var choice by remember(selected) { mutableStateOf(methods.find { it == PullMethod.Squash } ?: methods.firstOrNull()) }
        val write = PullWrite.Action(target, selected, choice)
        Heading(selected.title)
        if (methods.isNotEmpty()) {
          FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            methods.forEach { method -> Pill(method.title, choice == method) { choice = method } }
          }
        }
        val source = "${target.headRepository ?: target.ref.key.repository} · ${target.headBranch}"
        val description = when (selected) {
          PullAction.Merge -> "${choice?.title} into ${target.baseBranch}. This cannot be undone."
          PullAction.EnableAutoMerge -> "${choice?.title} into ${target.baseBranch} when requirements pass."
          PullAction.UpdateBranch -> "${choice?.title} · Update $source from ${target.baseBranch}."
          PullAction.Close -> "Close without merging into ${target.baseBranch}?"
          PullAction.DeleteBranch -> "Permanently delete $source?"
          PullAction.ApproveWorkflows -> "Allow this branch’s workflows to run? Only approve code you trust."
          else -> null
        }
        if (description != null) Txt(description, Fast.type.body, Fast.colors.foreground)
        val danger = selected == PullAction.Close || selected == PullAction.DeleteBranch
        SheetButton("Confirm ${selected.title.lowercase()}", {
          close()
          store.write(view.ref, write)
        }, if (danger) ButtonTone.Danger else ButtonTone.Primary, write.allowed(view) && !view.writing && !view.needsRefresh)
      }
      change != null -> {
        val write = PullWrite.Change(target, change)
        val title = if (change.kind == null) {
          if (change.selected) "Remove label" else "Add label"
        } else if (change.selected) "Remove review request" else "Request review"
        Heading(title)
        Txt(change.display, Fast.type.body, Fast.colors.foreground)
        SheetButton("Confirm", { close(); store.write(view.ref, write) }, enabled = write.allowed(view) && !view.writing && !view.needsRefresh)
      }
      else -> {
        controls.actions.forEach { option ->
          SheetButton(option.title, { action = option }, if (option == PullAction.Merge) ButtonTone.Primary else ButtonTone.Secondary)
        }
        if (controls.labels) SheetButton("Edit labels", { reviewers = false }, ButtonTone.Secondary)
        if (controls.reviewers) SheetButton("Edit reviewers", { reviewers = true }, ButtonTone.Secondary)
      }
    }
    SheetButton("Cancel", close, ButtonTone.Secondary)
  }
}

private val PullCandidate.display get() = when (kind) {
  "team" -> "Team · $name"
  "user" -> "@$name"
  else -> name
}

@Composable
private fun CandidateSheet(
  store: PullRequestsStore,
  target: PullTarget,
  reviewers: Boolean,
  close: () -> Unit,
  choose: (PullCandidate) -> Unit,
) {
  var options by remember { mutableStateOf<PullCandidates?>(null) }
  var failed by remember { mutableStateOf(false) }
  var query by remember { mutableStateOf("") }
  LaunchedEffect(target, reviewers) {
    try {
      options = store.candidates(target, reviewers)
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      failed = true
    }
  }
  FastSheet(true, close) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Heading(if (reviewers) "Edit reviewers" else "Edit labels")
      val page = options
      when {
        failed -> Banner("Couldn’t load choices. Refresh the pull request and try again.")
        page == null -> Txt("Loading…", Fast.type.body, Fast.colors.foregroundMuted)
        else -> {
          TextEntry("Filter", query) { query = it }
          if (page.truncated) Banner("Only the first set of results is available.")
          val rows = remember(page, query) { page.items.filter { it.name.contains(query, true) }.sortedByDescending { it.selected } }
          if (rows.isEmpty()) Txt("No matches", Fast.type.body, Fast.colors.foregroundMuted)
          LazyColumn(Modifier.weight(1f, fill = false)) {
            items(rows, key = { "${it.kind}:${it.id}" }, contentType = { "candidate" }) { item ->
              SheetButton((if (item.selected) "✓ " else "") + item.display, { choose(item) }, ButtonTone.Secondary)
            }
          }
        }
      }
      SheetButton("Cancel", close, ButtonTone.Secondary)
    }
  }
}
