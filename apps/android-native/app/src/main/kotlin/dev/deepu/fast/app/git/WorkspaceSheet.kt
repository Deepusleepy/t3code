package dev.deepu.fast.app.git

import dev.deepu.fast.app.settings.PushedPage

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.changes.ChangesScreen
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.details.visibleTools
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.changes.ChangeScope
import dev.deepu.fast.core.changes.Changes
import dev.deepu.fast.core.changes.Read
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.git.*
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.RunningWork
import dev.deepu.fast.core.sidechat.conversation

internal enum class GitPage { Menu, Overview, Commit, Changes, Pulls, Agents }

@Composable
internal fun WorkspaceSheet(store: GitStore, visible: Boolean, dismiss: () -> Unit,
  overview: @Composable (Boolean, () -> Unit) -> Unit,
) {
  val app = LocalContext.current.applicationContext as? FastApp
  val active = app?.activeThread?.collectAsStateWithLifecycle()?.value
  val ref = remember(store, visible) { active }
  if (app == null || ref == null || active != ref || !visible) {
    if (visible) PushedPage(dismiss) { overview(false, dismiss) }
    return
  }
  val core = app.core
  val context = visibleTools(core, ref)
  val workspace = context.tools?.workspace(ref.threadId)
  val thread = context.row
  val state by store.state.collectAsStateWithLifecycle()
  val identity = context.tools?.identity
  val live = remember(core, ref, identity) {
    identity?.let { core.conversation(ref, it) }
  }
  val links = remember(thread?.pullRequests, ref) { runCatching { linkedPulls(ref, thread?.pullRequests) }.getOrNull() }
  var page by remember(store) { mutableStateOf(GitPage.Menu) }
  val back = { page = GitPage.Menu }
  val close = if (page == GitPage.Menu) dismiss else back
  BackHandler(onBack = close)
  when (page) {
    GitPage.Menu -> FastSheet(true, dismiss) {
      val counts by produceState<Pair<Int, Int>?>(null, workspace, identity, state.status) {
        value = null
        val tools = context.tools ?: return@produceState
        if (workspace == null || state.status?.dirty != true) return@produceState
        val result = Changes(tools, workspace).open(ChangeScope.Uncommitted)
        if (result is Read.Ready && !result.value.truncated) {
          val files = result.value.repositories.flatMap { it.files }
          if (files.isNotEmpty()) value = files.sumOf { it.info.additions } to files.sumOf { it.info.deletions }
        }
      }
      GitMenu(state.status, links?.size, state.canWrite, workspace != null, thread != null, dismiss, counts) { page = it }
    }
    GitPage.Overview, GitPage.Commit -> PushedPage(back) { overview(page == GitPage.Commit, back) }
    else -> Box(Modifier.fillMaxSize().background(Fast.colors.screen).modalBarrier()) {
      when {
        page == GitPage.Changes && workspace != null -> ChangesScreen(core, workspace, ChangeScope.Uncommitted, back, dismiss)
        page == GitPage.Pulls && thread != null && links != null -> LinkedPullsScreen(core, ref, thread, links, live, back)
        page == GitPage.Agents && thread != null -> {
          val shell = core.shell(ref.environmentId)?.collectAsStateWithLifecycle()?.value?.state
          val providers = core.facts.collectAsStateWithLifecycle().value[ref.environmentId]?.providers
          val agents = remember(shell?.threads, providers, thread, live) {
            val tasks = thread.backgroundTasks.filter { it.kind == BackgroundKind.Subagent }
            buildList {
              shell?.threads?.forEach { child ->
                if (child.lineage.parent != ref.threadId || child.lineage.kind != LineageKind.Subagent || child.deletedAt.isPresent) return@forEach
                val running = child.activityLive ?: child.status.isActive
                val task = tasks.find { it.childThread == child.id }
                val work = RunningWork(task?.id ?: child.id.value, RunningKind.Subagent, child.title, null, child.id,
                  task?.needsUser == true, task?.nativeItemId)
                val status = when {
                  running -> "Running"
                  child.status == RunStatus.Failed -> "Failed"
                  child.status == RunStatus.Interrupted || child.status == RunStatus.Cancelled -> "Stopped"
                  else -> "Finished"
                }
                val start = child.latestRunStartedAt
                val end = child.latestRunCompletedAt
                val elapsed = if (start.isPresent && (running || end.isPresent)) {
                  val until = if (running) System.currentTimeMillis() else end.epochMs
                  "${((until - start.epochMs) / 1000).coerceAtLeast(0)}s"
                } else null
                val driver = providers?.find { it.instanceId == child.providerInstanceId }?.driver ?: child.providerInstanceId
                add(WorkspaceAgent(child.id.value, child.title, driver, child.model, status, elapsed, child.lastError ?: child.preview,
                  if (running) live?.stopTarget(work) else null))
              }
              tasks.filter { it.childThread == null || shell?.threads?.get(it.childThread!!.value) == null }.forEach { task ->
                val work = RunningWork(task.id, RunningKind.Subagent, task.label, null, task.childThread, task.needsUser, task.nativeItemId)
                add(WorkspaceAgent("task:${task.id}", task.label ?: "Agent", null, null, "Running", null, null, live?.stopTarget(work)))
              }
            }
          }
          AgentsScreen(thread.title, agents, back, live)
        }
        else -> Column { ToolHeader("Workspace", "Unavailable", back) }
      }
    }
  }
}

private val commitIcon = Glyph("M2 12h5 M17 12h5 M7 12a5 5 0 1 0 10 0a5 5 0 1 0 -10 0")

@Composable
internal fun GitMenu(status: GitStatus?, linked: Int?, writable: Boolean, changes: Boolean, agents: Boolean,
  close: () -> Unit, counts: Pair<Int, Int>? = null, go: (GitPage) -> Unit,
) {
  val subtitle = status?.let { listOfNotNull(it.changedFiles?.let { n -> "$n changed" },
    if (it.behind > 0) GitWords.behind(it.behind) else null, if (it.ahead > 0) GitWords.ahead(it.ahead) else null).joinToString(" · ") }
  ToolHeader(status?.branch ?: "Git", subtitle, null, inset = false) { ToolButton(Glyphs.Close, GitWords.close, close) }
  Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
    Spacer(Modifier.height(18.dp))
    if (linked != null) MenuRow("Pull requests", Glyphs.PullRequest, linked.toString()) { go(GitPage.Pulls) }
    if (writable && status?.dirty == true && status.branch != null) MenuRow("Commit", commitIcon) { go(GitPage.Commit) }
    if (changes) MenuRow("Review changes", Glyphs.Changes, counts = counts) { go(GitPage.Changes) }
    if (agents) MenuRow("Agents", Glyphs.Robot) { go(GitPage.Agents) }
    MenuRow("Git overview", Glyphs.Dots, last = true) { go(GitPage.Overview) }
  }
}

@Composable
@NonRestartableComposable
private fun MenuRow(label: String, glyph: Glyph, value: String? = null, last: Boolean = false, counts: Pair<Int, Int>? = null, click: () -> Unit) {
  Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).fastClickable(Press.Row, onClick = click).padding(horizontal = 16.dp),
    Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
    Icon(glyph, Fast.colors.iconMuted, 19.dp)
    Txt(label, Fast.type.body, Fast.colors.foreground, Modifier.weight(1f))
    if (counts != null) ChangeCounts(counts.first, counts.second)
    if (value != null) Txt(value, Fast.type.footnote, Fast.colors.foregroundMuted)
    Icon(Glyphs.ChevronRight, Fast.colors.iconMuted, 16.dp)
  }
  if (!last) Spacer(Modifier.padding(start = 48.dp, end = 15.dp).fillMaxWidth().height(.5.dp).background(Fast.colors.separator))
}
