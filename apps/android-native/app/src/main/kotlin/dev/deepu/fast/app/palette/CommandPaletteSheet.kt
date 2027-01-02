package dev.deepu.fast.app.palette

import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.palette.PaletteEntry.Command
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.LogicalProjectScope

@Composable
internal fun CommandPaletteSheet(
  visible: Boolean,
  engine: CommandPaletteEngine,
  onDismissRequest: () -> Unit,
  onCommand: (Command) -> Unit,
  onProject: (LogicalProjectScope) -> Unit,
  onThread: (ThreadRef) -> Unit,
) {
  var closed by remember(visible) { mutableStateOf(false) }
  val close: (PaletteEntry?) -> Unit = { entry ->
    if (visible && !closed) {
      closed = true
      onDismissRequest()
      when (entry) {
        is Command -> onCommand(entry)
        is PaletteEntry.Project -> onProject(entry.scope)
        is PaletteEntry.Thread -> onThread(entry.ref)
        null -> Unit
      }
    }
  }
  val dismiss = { close(null) }
  FastSheet(visible, dismiss, Modifier.onPreviewKeyEvent {
    if (it.key != Key.Escape) return@onPreviewKeyEvent false
    if (it.type == KeyEventType.KeyUp) dismiss()
    true
  }) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    val renderedQuery = query
    val sections = remember(renderedQuery, engine) { engine.search(renderedQuery) }
    val top = sections.firstOrNull()?.entries?.first()
    fun submit() {
      val current = query
      val result = if (current == renderedQuery) top else engine.search(current).firstOrNull()?.entries?.first()
      result?.let(close)
    }
    val colors = Fast.colors
    LaunchedEffect(visible) {
      if (visible) {
        query = ""
        scroll.requestScrollToItem(0)
        focus.requestFocus()
      }
    }
    Row(
      Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      ValueField(
        value = query,
        onValueChange = {
          query = it.cappedQuery()
          scroll.requestScrollToItem(0)
        },
        modifier = Modifier.weight(1f).focusRequester(focus)
          .semantics { contentDescription = "Search everything" }
          .onPreviewKeyEvent {
            if (it.key != Key.Enter && it.key != Key.NumPadEnter) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyUp) submit()
            true
          },
        textStyle = Fast.type.body.copy(color = colors.foreground),
        cursorBrush = SolidColor(colors.primaryText),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        onKeyboardAction = { submit() },
        decorator = { inner ->
          Row(
            Modifier.fillMaxWidth().background(colors.choice, Fast.radius.fieldShape)
              .border(Fast.size.hairline, colors.border, Fast.radius.fieldShape)
              .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(Glyphs.Search, colors.iconMuted, 20.dp)
            Box(Modifier.weight(1f)) {
              if (query.isEmpty()) Txt("Search everything", Fast.type.body, colors.foregroundMuted, maxLines = 1)
              inner()
            }
            if (query.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", {
              query = ""
              scroll.requestScrollToItem(0)
              focus.requestFocus()
            })
          }
        },
      )
      Pressable(dismiss, Modifier.heightIn(min = 48.dp), label = "Cancel") {
        Txt("Cancel", Fast.type.footnoteMedium, colors.primaryText, Modifier.padding(horizontal = 12.dp))
      }
    }
    LazyColumn(
      Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 520.dp).padding(horizontal = 12.dp),
      state = scroll,
      contentPadding = PaddingValues(bottom = 16.dp),
    ) {
      if (sections.isEmpty()) item {
        EmptyState("No matches", "Try another command, project or thread.", Modifier.fillMaxWidth())
      }
      for (section in sections) {
        item(key = section.title, contentType = "header") {
          Txt(section.title, Fast.type.footnoteMedium, colors.foregroundMuted,
            Modifier.padding(start = 8.dp, top = 16.dp, bottom = 4.dp).semantics { heading() })
        }
        items(section.entries, key = { it.key }, contentType = { "result" }) { entry ->
          PaletteRow(entry, entry === top, close)
        }
      }
    }
  }
}

private fun String.cappedQuery(): String {
  val limit = 200
  if (length <= limit) return this
  return take(if (Character.isSurrogatePair(this[limit - 1], this[limit])) limit - 1 else limit)
}

@Composable
@NonRestartableComposable
private fun PaletteRow(entry: PaletteEntry, first: Boolean, onSelect: (PaletteEntry) -> Unit) {
  val colors = Fast.colors
  Row(
    Modifier.fillMaxWidth().clip(Fast.radius.fieldShape)
      .then(if (first) Modifier.background(colors.choice) else Modifier)
      .semantics {
        role = Role.Button
        selected = first
      }
      .fastClickable(FastPressFeedback.Outline) { onSelect(entry) }.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    when (entry) {
      is Command -> Icon(entry.glyph(), colors.icon, 22.dp)
      is PaletteEntry.Project -> ProjectChip(entry.title, size = 22.dp)
      is PaletteEntry.Thread -> Icon(Glyphs.Message, colors.icon, 22.dp)
    }
    Column(Modifier.weight(1f)) {
      Txt(entry.title, Fast.type.bodyMedium, colors.foreground, maxLines = 1)
      if (entry.detail.isNotEmpty()) {
        Txt(entry.detail, Fast.type.label, colors.foregroundMuted,
          Modifier.padding(top = 2.dp).background(colors.choice, Fast.radius.fieldShape)
            .padding(horizontal = 8.dp, vertical = 2.dp), maxLines = 1)
      }
    }
    if (first) Icon(Glyphs.ArrowBackUp, colors.iconMuted, 18.dp)
  }
}

private fun Command.glyph() = when (this) {
  Command.NewChat -> Glyphs.Pencil
  Command.SwitchHost -> Glyphs.Globe
  Command.CustomizeTabs -> Glyphs.Filters
  Command.Chats -> Glyphs.Message
  Command.Inbox -> Glyphs.Inbox
  Command.Pulls -> Glyphs.PullRequest
  Command.Usage -> Glyphs.Usage
  Command.Issues -> Glyphs.AlertCircle
  Command.Schedules, Command.Workflows -> Glyphs.Clock
  Command.Access -> Glyphs.Shield
  Command.Mcp -> Glyphs.Terminal
  Command.Providers -> Glyphs.Robot
  Command.Projects -> Glyphs.Folder
  Command.SourceControl -> Glyphs.PullRequest
  Command.Settings -> Glyphs.Settings
  Command.Appearance -> Glyphs.Eye
  Command.Connect -> Glyphs.Link
  Command.ToggleTheme -> Glyphs.Sparkle
}
