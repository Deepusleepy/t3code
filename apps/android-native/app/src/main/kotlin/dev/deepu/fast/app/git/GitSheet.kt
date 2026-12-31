package dev.deepu.fast.app.git

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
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
  FastSheet(visible, onDismissRequest) {
    key(store) {
      val state by store.state.collectAsState()
      GitContent(state, store::refresh, store::search, store::more, store::submit, onDismissRequest)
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
) {
  val status = state.status
  val branch = status?.branch
  val colors = Fast.colors
  var message by rememberSaveable { mutableStateOf("") }
  var creating by rememberSaveable { mutableStateOf(false) }
  var name by rememberSaveable { mutableStateOf("") }
  var pending by remember(branch) { mutableStateOf<GitAction?>(null) }
  val ready = state.ready && pending == null
  val switch = ready && state.canSwitch
  val canCommit = ready && branch != null && status.dirty && validCommitMessage(message)
  LaunchedEffect(state.result) {
    when (state.result?.operation) {
      GitOperation.Commit, GitOperation.CommitPush -> message = ""
      GitOperation.Create -> {
        creating = false
        name = ""
      }
      else -> Unit
    }
  }
  fun push(action: GitAction) {
    if (status?.isDefault == true) pending = action else submit(action, branch)
  }
  Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).padding(horizontal = 16.dp).semantics { paneTitle = GitWords.title }) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(GitWords.title, Fast.type.title, colors.foreground, Modifier.weight(1f).semantics { heading() })
      Pressable(refresh, Modifier.size(48.dp).clip(CircleShape), enabled = state.busy == null && !state.refreshing, label = GitWords.refresh) {
        Icon(Glyphs.Refresh, colors.foreground, 20.dp)
      }
      Pressable(dismiss, Modifier.size(48.dp).clip(CircleShape), label = GitWords.close) {
        Icon(Glyphs.Close, colors.foreground, 20.dp)
      }
    }
    Column {
      val action = pending
      if (action != null && branch != null) {
        Txt(GitWords.confirm(branch), Fast.type.bodyMedium, colors.foreground, Modifier.announce())
        Row {
          Action(GitWords.cancel, true, Modifier.weight(1f)) { pending = null }
          Action(GitWords.confirm, state.ready, Modifier.weight(1f)) {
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
    if (status == null) return@Column
    if (!status.isRepo) {
      Notice(GitWords.noRepo, false)
      return@Column
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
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
            Row {
              Action(GitWords.pull, ready && branch != null && status.hasUpstream, Modifier.weight(1f)) { submit(GitAction.Pull, branch) }
              Action(GitWords.push, ready && branch != null, Modifier.weight(1f)) { push(GitAction.Push) }
            }
          }
        }
      }
      if (state.canWrite && status.dirty && branch != null) item("commit", contentType = "commit") {
        GroupedCard(Modifier.padding(top = 16.dp), header = GitWords.quickCommit) {
          Field(GitWords.message, message, ready, multiline = true) { message = it }
          val invalid = message.isNotBlank() && !validCommitMessage(message)
          Txt(if (invalid) GitWords.invalidMessage else GitWords.commitScope, Fast.type.footnote,
            if (invalid) colors.dangerForeground else colors.foregroundMuted, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).announce())
          GroupedDivider()
          Row {
            Action(GitWords.commit, canCommit, Modifier.weight(1f)) { submit(GitAction.Commit(message), branch) }
            Action(GitWords.commitPush, canCommit, Modifier.weight(1f)) { push(GitAction.Commit(message, push = true)) }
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
            Action(GitWords.createAndSwitch, switch && validBranchName(name), Modifier.fillMaxWidth()) { submit(GitAction.Create(name), branch) }
          } else Field(GitWords.search, state.query, true, change = search)
        }
      }
      if (!creating || !state.canSwitch) {
        items(state.branches, key = { "${it.remote}:${it.name}" }, contentType = { "branch" }) { ref ->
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
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(Fast.radius.smallShape).semantics { selected = active },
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
private fun Field(label: String, value: String, enabled: Boolean, multiline: Boolean = false, change: (String) -> Unit) {
  val colors = Fast.colors
  BasicTextField(
    value, change, Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = label },
    enabled = enabled, singleLine = !multiline, maxLines = if (multiline) 5 else 1,
    textStyle = Fast.type.body.copy(color = colors.foreground), cursorBrush = SolidColor(colors.primaryText),
    decorationBox = { input ->
      Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Txt(label, Fast.type.body, colors.foregroundMuted)
        input()
      }
    },
  )
}

@Composable
private fun Action(label: String, enabled: Boolean, modifier: Modifier = Modifier, click: () -> Unit) {
  Pressable(click, modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(Fast.radius.smallShape), enabled, fadeWhenDisabled = false) {
    Txt(label, Fast.type.bodyMedium.copy(textAlign = TextAlign.Center), if (enabled) Fast.colors.primaryText else Fast.colors.foregroundMuted, Modifier.padding(8.dp))
  }
}

@Composable
private fun Badge(label: String, modifier: Modifier) {
  Txt(label, Fast.type.labelMediumTnum, Fast.colors.foreground, modifier.background(Fast.colors.sheet, CircleShape).padding(horizontal = 12.dp, vertical = 5.dp))
}

private fun Modifier.announce() = semantics { liveRegion = LiveRegionMode.Polite }

@Composable
private fun Loading(text: String) {
  SteppedShimmer(text, Fast.type.footnoteMedium, Modifier.padding(vertical = 8.dp).announce(), maxLines = 2)
}

@Composable
private fun Notice(text: String, error: Boolean) {
  Txt(text, Fast.type.footnoteMedium, if (error) Fast.colors.dangerForeground else Fast.colors.foreground, Modifier.padding(12.dp).announce(), maxLines = 4)
}
