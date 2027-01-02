package dev.deepu.fast.app.newthread

import dev.deepu.fast.app.ui.ComposerRadius
import dev.deepu.fast.app.ui.ComposerRow
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import dev.deepu.fast.app.picker.composerAnchor
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.deepu.fast.app.design.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.picker.ModelPill
import dev.deepu.fast.app.picker.UsageModes
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.Txt

internal enum class DraftPanel { Project, Computer, Checkout, Branch, Git, Files, Add }

private val mic = Glyph("M9 5a3 3 0 1 1 6 0v7a3 3 0 1 1 -6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3")

@Composable
internal fun FullDraft(
  project: String?, computer: String?, tools: Boolean, enabled: Boolean, onBack: () -> Unit,
  open: (DraftPanel) -> Unit, composer: @Composable () -> Unit,
) {
  Box(Modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.safeDrawing)) {
    val source = rememberGlassBackdrop()
    Column(Modifier.fillMaxSize().padding(top = FastGeometry.threadHeader)) {
      Backdrop(source, modifier = Modifier.weight(1f), background = Fast.colors.screen) {
        Layout(modifier = Modifier.fillMaxSize().clipToBounds(), content = {
          val size = (LocalConfiguration.current.screenWidthDp * .061f).coerceIn(21f, 24f)
          val style = FastDesign.threadTitle.copy(fontSize = size.sp, lineHeight = (size * 1.3f).sp,
            fontWeight = FontWeight.Medium, letterSpacing = (-.03f).em, textAlign = TextAlign.Center)
          val colors = Fast.colors
          val rule = colors.foregroundTertiary
          Column(Modifier.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Txt("What should we build", style, colors.foreground)
            Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
              Txt("in ", style, colors.foreground)
              Box(Modifier.weight(1f, fill = false).heightIn(min = 44.dp).clip(PanelShape(8.dp))
                .fastClickable(FastPressFeedback.Row, enabled) { open(DraftPanel.Project) }
                .semantics { contentDescription = "Choose project" }, contentAlignment = Alignment.Center) {
                Txt(project ?: "Choose project", style.copy(fontWeight = FontWeight.Medium, letterSpacing = (-.035f).em),
                  colors.foreground, Modifier.drawBehind {
                    val line = 1.dp.roundToPx().toFloat()
                    val y = this.size.height + 1.dp.roundToPx()
                    drawLine(rule, Offset(0f, y), Offset(this.size.width, y), line)
                  }, maxLines = 1)
              }
              Txt("?", style, colors.foreground)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.heightIn(min = 44.dp).clip(CircleShape).semantics { contentDescription = "Choose computer" }
              .fastClickable(FastPressFeedback.Row, enabled) { open(DraftPanel.Computer) }.padding(horizontal = 6.dp),
              Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
              Icon(computerIcon(computer.orEmpty()), colors.foregroundMuted, 17.dp)
              Txt(computer?.let { "on $it" } ?: "Choose computer", Fast.type.body.copy(fontSize = 16.sp),
                colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 1)
              Icon(Glyphs.ChevronRight, colors.foregroundMuted, 16.dp)
            }
          }
          Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Selector(FolderIcon, project ?: "Choose project", enabled) { open(DraftPanel.Project) }
            Selector(computerIcon(computer.orEmpty()), computer ?: "Choose computer", enabled) { open(DraftPanel.Computer) }
          }
        }) { children, bounds ->
          val extra = bounds.maxHeight - 130.dp.roundToPx()
          val prompt = children[if (extra >= 0) 0 else 1].measure(bounds.copy(minWidth = 0, minHeight = 0))
          val y = if (extra >= 0) (bounds.maxHeight - prompt.height) / 2 - (extra * .165f).toInt() else 0
          layout(bounds.maxWidth, bounds.maxHeight) {
            prompt.placeRelative((bounds.maxWidth - prompt.width) / 2, y.coerceAtLeast(0))
          }
        }
      }
      CompositionLocalProvider(LocalGlassBackdrop provides source) {
        Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = Fast.size.readableMaxWidth)
          .fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 4.dp)) { composer() }
      }
    }
    CompositionLocalProvider(LocalGlassBackdrop provides source) {
      PageHeader("New thread", onBack, newThread = true) {
        if (tools) {
          ToolbarButton(FolderIcon, "Browse project files", { open(DraftPanel.Files) }, enabled)
          ToolbarButton(BranchIcon, "Git controls", { open(DraftPanel.Git) }, enabled)
        }
      }
    }
  }
}

@Composable
internal fun CheckoutRow(checkout: String, branch: String?, enabled: Boolean, open: (DraftPanel) -> Unit) {
  Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp).padding(bottom = 6.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    Selector(FolderIcon, checkout, enabled) { open(DraftPanel.Checkout) }
    if (branch != null) Selector(BranchIcon, branch, enabled) { open(DraftPanel.Branch) }
  }
}

@Composable
@NonRestartableComposable
private fun Selector(icon: Glyph, label: String, enabled: Boolean, click: () -> Unit) {
  val color = Fast.colors.foregroundMuted
  Row(Modifier.heightIn(min = 44.dp).clip(CircleShape).fastClickable(FastPressFeedback.Row, enabled, click),
    Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
    Icon(icon, color, 16.dp, strokeWidth = 1.75f)
    Txt(label, Fast.type.footnote.copy(fontSize = 14.sp), color, Modifier.widthIn(max = 190.dp), maxLines = 1)
    Icon(Glyphs.ChevronDown, color, 14.dp)
  }
}

@Composable
internal fun DraftCapsule(
  field: TextFieldState, focus: FocusRequester?, enabled: Boolean,
  driver: String, modes: UsageModes, modelLabel: String, onModel: () -> Unit, onPlus: () -> Unit,
  dictate: (() -> Unit)?, action: String?, canSend: Boolean, send: () -> Unit,
  hasAttachments: Boolean = false, modelName: String = modelLabel, editable: Boolean = enabled,
) {
  val colors = Fast.colors
  val shape = RoundedCornerShape(ComposerRadius)
  var focusedOnce by remember(focus) { mutableStateOf(false) }
  val initialFocus = if (focus != null) Modifier.focusRequester(focus) else Modifier
  LaunchedEffect(focus, editable) {
    if (focus != null && editable && !focusedOnce) focusedOnce = focus.requestFocus()
  }
  ComposerRow(field, hasAttachments, Modifier.fillMaxWidth().composerAnchor().heightIn(min = FastGeometry.composerHeight)
    .glassSurface(GlassStyle.Composer, ComposerRadius, stretch = true)
    .clip(shape).padding(4.dp)) { expanded, measured ->
    Box(Modifier.size(44.dp).clip(CircleShape).fastClickable(FastPressFeedback.Circle, enabled, onPlus)
      .semantics { contentDescription = "Add or change options" }, contentAlignment = Alignment.Center) {
      Icon(Glyphs.Plus, colors.foreground, 23.dp)
    }
    val style = Fast.type.body.copy(fontSize = 16.sp, lineHeight = 21.sp, color = colors.foreground)
    BasicTextField(
      state = field, enabled = editable, modifier = Modifier.heightIn(min = 44.dp).then(initialFocus).padding(vertical = 6.dp),
      onTextLayout = { measured(it) },
      textStyle = style, cursorBrush = Fast.theme.cursorBrush,
      lineLimits = TextFieldLineLimits.MultiLine(1, Fast.size.composerMaxLines),
      keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
      decorator = { inner ->
        Box(contentAlignment = Alignment.CenterStart) {
          if (field.text.isEmpty()) Txt("Ask anything", style.copy(color = colors.glassMuted), colors.glassMuted, maxLines = 1)
          inner()
        }
      },
    )
    Box(Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp).clip(CircleShape)
      .fastClickable(FastPressFeedback.Circle, enabled, onModel).semantics { contentDescription = modes.label(modelLabel) },
      contentAlignment = Alignment.Center) {
      ModelPill(driver, modes, modelName, expanded)
    }
    if (action == null && dictate == null) Spacer(Modifier.size(0.dp)) else {
      val sending = action != null
      Box(Modifier.size(44.dp).clip(CircleShape)
        .fastClickable(FastPressFeedback.Circle, if (sending) canSend else enabled, if (sending) send else checkNotNull(dictate))
        .semantics { contentDescription = action ?: "Dictate" }, contentAlignment = Alignment.Center) {
        if (sending) Box(Modifier.size(34.dp).background(if (canSend) colors.foreground else colors.sendDisabledFill, CircleShape),
          contentAlignment = Alignment.Center) {
          Icon(if (action == "Queue") Glyphs.Queue else Glyphs.ArrowUp,
            if (canSend) colors.screen else colors.sendDisabledIcon, 22.dp, strokeWidth = 2.4f)
        } else Icon(mic, colors.foreground, 20.dp)
      }
    }
  }
}
