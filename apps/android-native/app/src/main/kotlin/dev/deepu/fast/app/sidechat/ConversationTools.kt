package dev.deepu.fast.app.sidechat

import androidx.compose.foundation.background
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import dev.deepu.fast.app.glass.PanelShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.sidechat.*
import java.text.DateFormat
import java.util.Date

@Composable
fun SideChatsRow(state: Conversation, onNew: (() -> Unit)?, onSelect: (ThreadId?) -> Unit, modifier: Modifier = Modifier) {
  Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    val chip = Modifier.widthIn(max = 252.dp)
    if (onNew != null) ToolChip("Side chat", Glyphs.Plus, onNew, chip, enabled = state.pending == null)
    if (state.open != null) ToolChip("Main chat", Glyphs.ArrowBackUp, { onSelect(null) }, chip)
    for (chat in state.chats) {
      key(chat.id) {
        val active = state.open == chat.id
        ToolChip(
          chat.title.ifBlank { "Side chat" }, Glyphs.Message, { onSelect(chat.id) },
          chip.semantics {
            selected = active
            if (chat.running) stateDescription = "Running"
          },
          active = active, running = chat.running,
        )
      }
    }
  }
}

@Composable
fun SideChatSheet(onDismiss: () -> Unit, onStart: (String) -> Unit, busy: Boolean = false, available: Boolean = true, error: String? = null) {
  var question by remember { mutableStateOf("") }
  FastSheet(true, onDismiss, radius = 24.dp) {
    val focus = remember { FocusRequester() }
    val colors = Fast.colors
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(Glyphs.Close, "Close side chat", onDismiss, enabled = !busy)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
          Txt("New side chat", Fast.type.bodyMedium, colors.foreground, Modifier.semantics { heading() })
        }
        IconButton(Glyphs.ArrowUp, "Start side chat", { onStart(question.trim()) },
          tint = colors.primaryText, enabled = available && !busy && question.isNotBlank())
      }
      ValueField(
        value = question,
        readOnly = busy,
        onValueChange = { if (it.length <= CommandWire.MAX_TEXT_CHARS) question = it },
        modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Side question" }
          .background(colors.choice, PanelShape(16.dp)).padding(14.dp),
        textStyle = Fast.theme.composerTextStyle,
        cursorBrush = Fast.theme.cursorBrush,
        minLines = 1,
        maxLines = 6,
        decorator = { field ->
          if (question.isEmpty()) Txt("Ask a question", Fast.type.body, colors.foregroundMuted)
          field()
        },
      )
      if (error != null) Txt(error, Fast.type.footnote, colors.dangerForeground)
    }
    LaunchedEffect(focus) { focus.requestFocus() }
  }
}

@Composable
@NonRestartableComposable
fun ForkThreadSheet(point: ForkPoint, preview: String, onDismiss: () -> Unit, busy: Boolean = false, available: Boolean = true, error: String? = null, onFork: (ForkPoint) -> Unit) {
  val from = when (point) {
    ForkPoint.Latest -> "the latest stable reply"
    is ForkPoint.Reply -> "this reply"
    is ForkPoint.Checkpoint -> "this checkpoint"
  }
  FastSheet(true, onDismiss) {
    SheetContent("Fork thread", "Start a new thread from $from. The original stays unchanged.") {
      if (preview.isNotBlank()) {
        Txt(preview, Fast.type.body, Fast.colors.foreground,
          Modifier.fillMaxWidth().background(Fast.colors.secondary, Fast.radius.fieldShape).padding(14.dp), maxLines = 4)
      }
      if (error != null) Txt(error, Fast.type.footnote, Fast.colors.dangerForeground)
      SheetActions("Cancel", onDismiss, "Fork thread", available && !busy, !busy) { onFork(point) }
    }
  }
}

@Composable
fun RateLimitBanner(limit: RateLimit, nowMs: Long, onChange: (RateLimit) -> Unit, modifier: Modifier = Modifier, busy: Boolean = false) {
  val action = limit.action(nowMs)
  val time = remember(limit.resetMs) {
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(limit.resetMs))
  }
  val detail = when (action) {
    ResumeAction.Cancel -> if (nowMs < limit.resetMs) "Resumes at $time." else "Waiting to resume."
    ResumeAction.Now -> "The limit reset at $time."
    ResumeAction.AtReset -> "Your limit resets at $time."
  }
  val label = when (action) {
    ResumeAction.Cancel -> "Cancel auto-resume"
    ResumeAction.Now -> "Resume now"
    ResumeAction.AtReset -> "Resume at reset"
  }
  Column(modifier.fillMaxWidth().background(Fast.colors.groupedCard, Fast.radius.cardShape).padding(16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Icon(Glyphs.Clock, Fast.colors.primaryText, 20.dp)
      Txt("Usage limit reached", Fast.type.bodyBold, Fast.colors.foreground)
    }
    Txt(detail, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(top = 6.dp, bottom = 12.dp))
    FastButton(label, ButtonTone.Secondary, { onChange(limit) }, Modifier.fillMaxWidth(), enabled = !busy)
  }
}

@Composable
fun CitationPill(citation: Citation, onJump: (Citation) -> Unit, modifier: Modifier = Modifier) {
  val preview = remember(citation.comment, citation.text) {
    val text = (citation.comment?.takeIf { it.isNotBlank() } ?: citation.text).trim()
    val excerpt = if (text.length <= 120) text else text.take(119).dropLastWhile { it.isHighSurrogate() } + "…"
    excerpt.replace('\n', ' ').replace('\r', ' ')
  }
  ToolChip("“$preview”", Glyphs.ArrowBackUp, { onJump(citation) },
    modifier.semantics { contentDescription = "Jump to quoted reply: $preview" })
}

@Composable
@NonRestartableComposable
private fun ToolChip(
  label: String,
  glyph: Glyph,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  active: Boolean = false,
  enabled: Boolean = true,
  running: Boolean = false,
) {
  val shape = Fast.radius.buttonShape
  Pressable(onClick, modifier.heightIn(min = 48.dp).clip(shape)
    .background(if (active) Fast.colors.cardAlt else Fast.colors.secondary), enabled) {
    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Icon(glyph, Fast.colors.primaryText, 18.dp)
      Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f, fill = false), maxLines = 1)
      if (running) Dot(Fast.colors.primaryText, 7.dp)
    }
  }
}

@Composable
internal fun SheetContent(title: String, detail: String, content: @Composable ColumnScope.() -> Unit) {
  Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp)) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Txt(title, Fast.type.titleBold, Fast.colors.foreground, Modifier.semantics { heading() })
      if (detail.isNotBlank()) Txt(detail, Fast.type.body, Fast.colors.foregroundMuted)
    }
    content()
  }
}

@Composable
@NonRestartableComposable
internal fun SheetActions(cancel: String, onCancel: () -> Unit, action: String, enabled: Boolean = true, cancelEnabled: Boolean = true, onClick: () -> Unit) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    FastButton(cancel, ButtonTone.Secondary, onCancel, Modifier.weight(1f), enabled = cancelEnabled)
    FastButton(action, ButtonTone.Primary, onClick, Modifier.weight(1.35f), enabled = enabled)
  }
}
