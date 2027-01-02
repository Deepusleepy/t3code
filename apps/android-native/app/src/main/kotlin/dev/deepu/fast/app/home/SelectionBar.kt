package dev.deepu.fast.app.home

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.RowMenu
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.*
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.runtime.T3Core
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.launch

private data class Confirmation(val command: ThreadCommand, val refs: Set<ThreadRef>)

@Composable
fun ThreadSelectionBar(
  core: T3Core,
  selected: Set<ThreadRef>,
  visible: List<ThreadListRow>,
  onSelectionChange: (Set<ThreadRef>) -> Unit,
  modifier: Modifier = Modifier,
) {
  val actions = remember(core) { BulkThreadActions(core) }
  val refs = remember(visible) { visible.filter { it.onHost }.mapTo(linkedSetOf()) { it.ref } }
  val pinned = remember(visible) { visible.filter { it.pinned }.mapTo(mutableSetOf()) { it.ref } }
  ThreadSelectionBar(actions, selected, refs, onSelectionChange, modifier, pinned)
}

@Composable
fun ThreadSelectionBar(
  actions: BulkThreadActions,
  selected: Set<ThreadRef>,
  visible: Set<ThreadRef>,
  onSelectionChange: (Set<ThreadRef>) -> Unit,
  modifier: Modifier = Modifier,
  pinned: Set<ThreadRef> = emptySet(),
) {
  val scope = rememberCoroutineScope()
  var progress by remember(actions) { mutableStateOf<BulkProgress?>(null) }
  var result by remember(actions) { mutableStateOf<BulkResult?>(null) }
  BackHandler(enabled = progress != null) { actions.stopPending() }
  val active = remember(selected, visible) { selected.intersect(visible) }
  if (active != selected && progress == null && result == null) SideEffect { onSelectionChange(active) }
  var snooze by remember(actions, active.isEmpty(), visible) { mutableStateOf(false) }
  var confirm by remember(actions, active.isEmpty(), visible) { mutableStateOf<Confirmation?>(null) }
  val status = progress
  val outcome = result
  if (active.isEmpty() && status == null && outcome == null) return

  fun launchBatch(operation: suspend ((BulkProgress) -> Unit) -> BulkResult) {
    if (progress != null) return
    progress = BulkProgress(0, active.size)
    scope.launch {
      try {
        result = operation { progress = it }
      } finally {
        progress = null
      }
    }
  }

  fun run(command: ThreadCommand, refs: Set<ThreadRef> = active) {
    launchBatch { actions.run(refs, command, it) }
  }

  fun clear() {
    result = null
    onSelectionChange(emptySet())
  }

  Column(modifier.fillMaxWidth().padding(horizontal = 12.dp).glassSurface(GlassStyle.Composer, 24.dp).padding(horizontal = 10.dp, vertical = 4.dp)) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
      val queued = outcome?.queued?.size ?: 0
      val message = when {
        status != null -> "${status.completed} of ${status.total}"
        outcome == null -> "${active.size} selected"
        else -> buildString {
          append("${outcome.succeeded.size} ${if (outcome.isUndo) "undone" else "succeeded"}")
          if (queued > 0) append(" · $queued queued")
          append(" · ${outcome.failed.size} failed")
        }
      }
      Txt(message, Fast.type.footnoteBold, if (status == null && outcome?.failed?.isNotEmpty() == true) Fast.colors.statusAmber else Fast.colors.foreground,
        Modifier.weight(1f).padding(start = 6.dp).semantics { liveRegion = LiveRegionMode.Polite })
      if (status != null) {
        BarButton("Cancel", click = actions::stopPending)
      } else {
        if (outcome == null && visible.isNotEmpty() && active != visible) {
          BarButton("Select all visible") { onSelectionChange(visible) }
        }
        IconButton(Glyphs.Close, "Clear selection", ::clear)
      }
    }
    if (status == null) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
      if (outcome != null) {
        if (outcome.failed.isNotEmpty()) BarButton("Retry failed", Glyphs.Refresh) {
          launchBatch { actions.retryFailed(outcome, it) }
        }
        if (outcome.canUndo) BarButton("Undo", Glyphs.ArrowBackUp) {
          launchBatch { actions.undo(outcome, it) }
        }
        BarButton("Done", Glyphs.Check, ::clear)
      } else {
        BarButton("Settle", Glyphs.CheckCircle) { confirm = Confirmation(ThreadCommand.Settle, active) }
        BarButton("Snooze", Glyphs.Clock) { snooze = true }
        BarButton("Archive", Glyphs.Archive) { confirm = Confirmation(ThreadCommand.Archive, active) }
        val pin = remember(active, pinned) { active - pinned }
        val unpin = remember(active, pinned) { active.intersect(pinned) }
        if (pin.isNotEmpty()) BarButton("Pin", Glyphs.Pin) { run(ThreadCommand.Pin, pin) }
        if (unpin.isNotEmpty()) BarButton("Unpin", Glyphs.Pin) { run(ThreadCommand.Unpin, unpin) }
        BarButton("Mark unread", Glyphs.Mail) { run(ThreadCommand.MarkUnread) }
      }
    }
  }
  if (snooze) RowMenu("${active.size} selected", null, null, { snooze = false; run(it) }, { snooze = false }, first = MenuStep.Snooze)
  confirm?.let { (command, refs) ->
    val archive = command == ThreadCommand.Archive
    val label = if (archive) "Archive" else "Settle"
    FastSheet(true, { confirm = null }) {
      Column(Modifier.padding(horizontal = Fast.space.gutter).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Txt("$label ${refs.size} selected?", Fast.type.bodyBold, Fast.colors.foreground)
        Txt(if (archive) "Background work can stop. Queued messages, questions and guest links may be lost even if you undo."
          else "Background work can stop and questions may go unanswered.", Fast.type.footnote, Fast.colors.foregroundMuted)
        FastButton("$label threads", ButtonTone.Primary, { confirm = null; run(command, refs) }, Modifier.fillMaxWidth())
        FastButton("Cancel", ButtonTone.Secondary, { confirm = null }, Modifier.fillMaxWidth())
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun BarButton(label: String, glyph: Glyph? = null, click: () -> Unit) {
  Pressable(click, Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
      if (glyph != null) Icon(glyph, Fast.colors.primaryText, Fast.size.iconSmall)
      Txt(label, Fast.type.footnoteMedium, Fast.colors.primaryText)
    }
  }
}
