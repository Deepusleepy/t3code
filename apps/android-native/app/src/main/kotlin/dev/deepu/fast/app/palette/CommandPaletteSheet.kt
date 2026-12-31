package dev.deepu.fast.app.palette

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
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
  FastSheet(visible, onDismissRequest) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    val sections = remember(query, engine) { engine.search(query) }
    val top = sections.firstOrNull()?.entries?.first()
    val select: (PaletteEntry) -> Unit = { entry ->
      if (visible) {
        onDismissRequest()
        when (entry) {
          is Command -> onCommand(entry)
          is PaletteEntry.Project -> onProject(entry.scope)
          is PaletteEntry.Thread -> onThread(entry.ref)
        }
      }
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
      BasicTextField(
        value = query,
        onValueChange = { query = it.take(200); scroll.requestScrollToItem(0) },
        modifier = Modifier.weight(1f).focusRequester(focus)
          .semantics { contentDescription = "Search commands, projects and threads" }
          .onPreviewKeyEvent {
            if (it.key != Key.Enter && it.key != Key.NumPadEnter) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyUp) top?.let(select)
            true
          },
        singleLine = true,
        textStyle = Fast.type.body.copy(color = colors.foreground),
        cursorBrush = SolidColor(colors.primaryText),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { top?.let(select) }),
        decorationBox = { inner ->
          Row(
            Modifier.fillMaxWidth().background(colors.groupedCard, Fast.radius.fieldShape)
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
      Pressable(onDismissRequest, Modifier.heightIn(min = 48.dp), label = "Close palette") {
        Txt("Cancel", Fast.type.footnoteMedium, colors.primaryText, Modifier.padding(horizontal = 12.dp))
      }
    }
    LazyColumn(
      Modifier.fillMaxWidth().height(520.dp).padding(horizontal = 12.dp),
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
          PaletteRow(entry, entry === top) { select(entry) }
        }
      }
    }
  }
}

@Composable
private fun PaletteRow(entry: PaletteEntry, first: Boolean, onClick: () -> Unit) {
  val colors = Fast.colors
  Row(
    Modifier.fillMaxWidth().clip(Fast.radius.fieldShape)
      .then(if (first) Modifier.background(colors.secondary) else Modifier)
      .tap(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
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
          Modifier.padding(top = 2.dp).background(colors.groupedCard, Fast.radius.fieldShape)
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
  Command.Schedules -> Glyphs.Clock
  Command.Settings -> Glyphs.Settings
  Command.Appearance -> Glyphs.Eye
  Command.Connect -> Glyphs.Link
  Command.ToggleTheme -> Glyphs.Sparkle
}
