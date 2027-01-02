package dev.deepu.fast.app.git

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.git.*

@Composable
fun GitSheet(store: GitStore, visible: Boolean, onDismissRequest: () -> Unit) {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(store, visible, lifecycle) {
    if (visible) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { store.observe() }
  }
  WorkspaceSheet(store, visible, onDismissRequest) { commit, close ->
    key(store) {
      val state by store.state.collectAsStateWithLifecycle()
      GitContent(state, store::refresh, store::search, store::more, store::submit, close, store::editDraft, store::dismissLink, commit)
    }
  }
}

@Composable
internal fun GitContent(
  state: GitState,
  refresh: () -> Unit,
  search: (String) -> Unit,
  more: () -> Unit,
  submit: (GitAction, String?) -> Unit,
  dismiss: () -> Unit,
  editDraft: (GitStatus, (GitDraft) -> GitDraft) -> Unit,
) = GitContent(state, refresh, search, more, submit, dismiss, editDraft, null)

@Composable
private fun GitContent(
  state: GitState,
  refresh: () -> Unit,
  search: (String) -> Unit,
  more: () -> Unit,
  submit: (GitAction, String?) -> Unit,
  dismiss: () -> Unit,
  editDraft: (GitStatus, (GitDraft) -> GitDraft) -> Unit,
  dismissLink: ((CreatedWorktree) -> Unit)?,
  commit: Boolean = false,
) {
  val status = state.status
  val branch = status?.branch
  val colors = Fast.colors
  var creating by rememberSaveable { mutableStateOf(false) }
  var name by rememberSaveable { mutableStateOf("") }
  val draft = state.draft
  val message = draft.message
  val excluded = draft.excluded
  val files = status?.files.orEmpty()
  val paths = remember(files, excluded) { files.filterNotTo(linkedSetOf()) { it in excluded } }
  val selectedCount = paths.size
  var pending by remember(status) { mutableStateOf<GitAction?>(null) }
  val ready = state.ready && pending == null
  val switch = ready && state.canSwitch
  val canCommit = ready && branch != null && status.dirty && status.accepts(paths) && validCommitMessage(message)
  LaunchedEffect(state.result, state.unlinked) {
    if (state.result?.operation == GitOperation.Create || state.result?.operation == GitOperation.CreateWorktree || state.unlinked != null) {
      creating = false
      name = ""
    }
  }
  fun confirm(action: GitAction) {
    if (status?.guarded == true || action is GitAction.Commit && action.message == null) pending = action else submit(action, branch)
  }
  Column(Modifier.fillMaxWidth().fillMaxHeight().imePadding().navigationBarsPadding().semantics { paneTitle = GitWords.title }) {
    val summary = status?.let { listOfNotNull(it.changedFiles?.let { count -> "$count changed" },
      if (it.behind > 0) GitWords.behind(it.behind) else null).joinToString(" · ") }
    ToolHeader(branch ?: GitWords.title, summary, dismiss) {
      ToolButton(Glyphs.Refresh, GitWords.refresh, refresh, state.busy == null && !state.refreshing)
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
      val action = pending
      if (action != null && branch != null) {
        val commit = action as? GitAction.Commit
        val pushing = action == GitAction.Push || commit?.push == true
        val destination = when {
          status.isProtected -> "the protected branch $branch"
          status.isDefault -> "the default branch $branch"
          else -> branch
        }
        val verb = when {
          commit == null -> "Push"
          commit.message == null -> "Generate a message and commit"
          pushing -> "Commit and push"
          else -> "Commit"
        }
        val count = commit?.let { it.paths?.size ?: files.size }
        val selection = when (count) {
          null -> ""
          1 -> " 1 file"
          else -> " $count files"
        }
        Txt("$verb$selection to $destination?", Fast.type.bodyMedium, colors.foreground, Modifier.announce())
        Row {
          Action(GitWords.cancel, true, Modifier.weight(1f)) { pending = null }
          Action(if (pushing) GitWords.confirm else "Confirm commit", state.ready, Modifier.weight(1f)) {
            pending = null
            submit(action, branch)
          }
        }
      }
      val busy = state.busy
      val result = state.result
      val error = state.error
      val statusError = state.statusError
      if (busy != null) Loading(state.progress ?: GitWords.progress(busy))
      else if (error != null) Notice(error, true)
      else if (result != null) Notice(result.message, false)
      if (statusError != null) Notice(statusError, true)
      else if (state.refreshing && state.busy == null) Loading(GitWords.loading)
    }
    val unlinked = state.unlinked
    val blocker = state.worktreeBlocker
    if (blocker != null && blocker != state.error && (unlinked != null || creating && state.canSwitch && branch != null)) {
      Box(Modifier.padding(horizontal = 16.dp)) { Notice(blocker, false) }
    }
    if (unlinked != null) {
      GroupedCard(Modifier.padding(horizontal = 16.dp)) {
        Txt("Worktree created. Thread link unconfirmed.", Fast.type.bodyMedium, colors.foreground, Modifier.padding(12.dp).announce())
        Txt(unlinked.path, Fast.type.footnote, colors.foreground, Modifier.padding(horizontal = 12.dp))
        Row(Modifier.padding(8.dp)) {
          if (dismissLink != null) Action("Dismiss", state.busy == null, Modifier.weight(1f)) { dismissLink(unlinked) }
          Action("Retry link", switch && blocker == null, Modifier.weight(1f)) { submit(GitAction.RetryLink, branch) }
        }
      }
    }
    if (status == null) return@Column
    if (!status.isRepo) {
      Box(Modifier.padding(horizontal = 16.dp)) { Notice(GitWords.noRepo, false) }
      return@Column
    }
    val list = androidx.compose.foundation.lazy.rememberLazyListState(
      initialFirstVisibleItemIndex = if (commit && state.canWrite && status.dirty && branch != null) {
        if (files.isEmpty()) 1 else 2 + files.size
      } else 0,
    )
    LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
      item("status", contentType = "status") {
        GroupedCard {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Txt(branch ?: GitWords.detached, Fast.type.headline, colors.foreground, Modifier.semantics { heading() })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Badge(GitWords.ahead(status.ahead), Modifier.weight(1f, fill = false))
              Badge(GitWords.behind(status.behind), Modifier.weight(1f, fill = false))
            }
            Txt(GitWords.changes(status), Fast.type.footnote, colors.foreground)
            if (!state.canWrite) Txt(GitWords.readOnly, Fast.type.footnoteMedium, colors.foregroundMuted)
          }
          if (state.canWrite) {
            GroupedDivider()
            Row(Modifier.padding(8.dp)) {
              Action(GitWords.pull, ready && branch != null && status.hasUpstream, Modifier.weight(1f)) { submit(GitAction.Pull, branch) }
              Action(GitWords.push, ready && branch != null, Modifier.weight(1f)) { confirm(GitAction.Push) }
            }
          }
        }
      }
      if (state.canWrite && status.dirty && branch != null && files.isNotEmpty()) {
        item("selection", "selection") {
          FlowRow(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.Center) {
            Txt("$selectedCount of ${files.size} for commit", Fast.type.footnoteMedium, colors.foreground, Modifier.align(Alignment.CenterVertically))
            if (selectedCount < files.size) Action("Select all", ready) {
              editDraft(status) { it.copy(excluded = it.excluded - files.toSet()) }
            }
            if (selectedCount > 0) Action("Clear all", ready) {
              editDraft(status) { it.copy(excluded = it.excluded + files) }
            }
          }
        }
        itemsIndexed(files, key = { _, path -> "file:$path" }, contentType = { _, _ -> "file" }) { index, path ->
          val included = path !in excluded
          Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .groupRow(index == 0, index == files.lastIndex, 12.dp)
            .toggleable(included, interactionSource = null, indication = Press.Row, enabled = ready, role = Role.Checkbox) { checked ->
              editDraft(status) { it.copy(excluded = if (checked) it.excluded - path else it.excluded + path) }
            }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(path, Fast.type.footnote, colors.foreground, Modifier.weight(1f))
            if (included) Icon(Glyphs.CheckCircle, colors.primaryText, 20.dp)
          }
        }
      }
      if (state.canWrite && status.dirty && branch != null) item("commit", contentType = "commit") {
        GroupedCard(Modifier.padding(top = 16.dp), header = GitWords.quickCommit) {
          Field(GitWords.message, message, ready, multiline = true) { text -> editDraft(status) { it.copy(message = text) } }
          val invalid = message.isNotBlank() && !validCommitMessage(message)
          val scope = when {
            files.isEmpty() -> "Refresh to review your file selection before committing."
            invalid -> GitWords.invalidMessage
            else -> "Stages only selected files when you commit."
          }
          Txt(scope, Fast.type.footnote,
            if (invalid) colors.dangerForeground else colors.foregroundMuted, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).announce())
          if (message.isBlank()) {
            Action("Generate message & commit…", ready && status.accepts(paths), Modifier.fillMaxWidth()) {
              confirm(GitAction.Commit(null, paths = paths))
            }
          }
          GroupedDivider()
          Row(Modifier.padding(8.dp)) {
            Action(GitWords.commit, canCommit, Modifier.weight(1f)) { confirm(GitAction.Commit(message, paths = paths)) }
            Action(GitWords.commitPush, canCommit, Modifier.weight(1f)) { confirm(GitAction.Commit(message, push = true, paths = paths)) }
          }
        }
      }
      item("search", contentType = "search") {
        Row(Modifier.padding(top = 8.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
          Txt(GitWords.branches, Fast.type.bodyMedium, colors.foreground, Modifier.weight(1f).semantics { heading() })
          if (state.canSwitch) Action(if (creating) GitWords.cancel else GitWords.create, switch) {
            if (!creating) name = state.query
            creating = !creating
          }
        }
        GroupedCard {
          if (creating && state.canSwitch) {
            Field(GitWords.name, name, switch) { name = it }
            if (name.isNotEmpty() && !validBranchName(name)) Notice(GitWords.invalidName, true)
            val valid = switch && validBranchName(name) && name != branch
            Action(GitWords.createAndSwitch, valid, Modifier.fillMaxWidth()) { submit(GitAction.Create(name), branch) }
            if (branch != null && unlinked == null) {
              GroupedDivider()
              Txt("Start from $branch in a separate folder. Uncommitted changes stay here.",
                Fast.type.footnote, colors.foregroundMuted, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
              Action("Create worktree and link thread", valid && blocker == null, Modifier.fillMaxWidth()) {
                submit(GitAction.CreateWorktree(name), branch)
              }
            }
          } else Field(GitWords.search, state.query, true, change = search)
        }
      }
      if (!creating || !state.canSwitch) {
        itemsIndexed(state.branches, key = { _, ref -> "${ref.remote}:${ref.name}" }, contentType = { _, _ -> "branch" }) { index, ref ->
          val active = !ref.remote && ref.name == branch
          val occupied = !active && ref.worktree != null
          val label = when {
            active -> GitWords.current
            occupied -> GitWords.occupied
            ref.remote -> GitWords.remote
            else -> GitWords.local
          }
          val enabled = switch && !active && !occupied && !ref.current && !state.searching && state.branchError == null
          Pressable({ submit(GitAction.Checkout(ref), branch) },
            Modifier.fillMaxWidth().heightIn(min = 56.dp).groupRow(index == 0, index == state.branches.lastIndex, 12.dp).semantics { selected = active },
            enabled = enabled, fadeWhenDisabled = false) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
              Column(Modifier.weight(1f)) {
                Txt(ref.name, Fast.type.bodyMedium, if (enabled) colors.foreground else colors.foregroundMuted)
                Txt(label, Fast.type.footnote, colors.foregroundMuted)
              }
              if (active) Icon(Glyphs.Check, colors.primaryText, 22.dp)
            }
          }
        }
        item("end", contentType = "end") {
          val branchError = state.branchError
          when {
            state.searching -> Loading(GitWords.searching)
            branchError != null -> Notice(branchError, true)
            state.next != null -> Action(GitWords.more, true, Modifier.fillMaxWidth(), more)
            state.branches.isEmpty() -> Notice(GitWords.empty, false)
          }
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun Field(label: String, value: String, enabled: Boolean, multiline: Boolean = false, change: (String) -> Unit) {
  val colors = Fast.colors
  ValueField(
    value, change, Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = label },
    enabled = enabled, maxLines = if (multiline) 5 else 1,
    textStyle = Fast.type.body.copy(color = colors.foreground), cursorBrush = SolidColor(colors.primaryText),
    decorator = { input ->
      Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Txt(label, Fast.type.body, colors.foregroundMuted)
        input()
      }
    },
  )
}

@Composable
@NonRestartableComposable
private fun Action(label: String, enabled: Boolean, modifier: Modifier = Modifier, click: () -> Unit) {
  val colors = Fast.colors
  Box(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 4.dp)
    .clip(CircleShape).background(colors.foreground.copy(alpha = .055f)).fastClickable(Press.Circle, enabled, click), contentAlignment = Alignment.Center) {
    Txt(label, Fast.type.bodyMedium.copy(textAlign = TextAlign.Center), if (enabled) Fast.colors.primaryText else Fast.colors.foregroundMuted, Modifier.padding(8.dp), maxLines = 1)
  }
}

@Composable
@NonRestartableComposable
private fun Badge(label: String, modifier: Modifier) {
  Txt(label, Fast.type.labelMediumTnum, Fast.colors.foreground, modifier.background(Fast.colors.choice, CircleShape).padding(horizontal = 12.dp, vertical = 5.dp))
}

private fun Modifier.announce() = semantics { liveRegion = LiveRegionMode.Polite }

@Composable
@NonRestartableComposable
private fun Loading(text: String) {
  SteppedShimmer(text, Fast.type.footnoteMedium, Modifier.padding(vertical = 8.dp).announce(), maxLines = 2)
}

@Composable
@NonRestartableComposable
private fun Notice(text: String, error: Boolean) {
  Txt(text, Fast.type.footnoteMedium, if (error) Fast.colors.dangerForeground else Fast.colors.foreground, Modifier.padding(12.dp).announce(), maxLines = 4)
}
