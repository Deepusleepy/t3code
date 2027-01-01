package dev.deepu.fast.app.newthread

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.deepu.fast.app.design.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.picker.ModelMark
import dev.deepu.fast.app.picker.UsageModes
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.Txt
import kotlin.math.roundToInt

internal enum class DraftPanel { Project, Computer, Checkout, Branch, Git, Files, Add }

private val expand = Glyph("M4 10V4H10 M14 20H20V14 M4 4L10 10 M20 20L14 14")
private val mic = Glyph("M9 5a3 3 0 1 1 6 0v7a3 3 0 1 1 -6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3")

@Composable
internal fun FullDraft(
  project: String?, computer: String?, tools: Boolean, enabled: Boolean, onBack: () -> Unit,
  open: (DraftPanel) -> Unit, composer: @Composable () -> Unit,
) {
  val source = rememberGlassBackdrop()
  Box(Modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.safeDrawing)) {
    Backdrop(source, background = Fast.colors.screen) {}
    CompositionLocalProvider(LocalGlassBackdrop provides source) {
      Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        PageHeader("New thread", onBack, newThread = true) {
          if (tools) {
            ToolbarButton(FolderIcon, "Browse project files", { open(DraftPanel.Files) }, enabled)
            ToolbarButton(BranchIcon, "Git controls", { open(DraftPanel.Git) }, enabled)
          }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
          val size = (maxWidth.value * .061f).coerceIn(21f, 24f)
          val style = FastDesign.threadTitle.copy(fontSize = size.sp, lineHeight = (size * 1.3f).sp,
            fontWeight = FontWeight.Medium, letterSpacing = (-.03f).em, textAlign = TextAlign.Center)
          val colors = Fast.colors
          val rule = colors.foregroundTertiary
          if (maxHeight >= 130.dp) Column(Modifier.align(Alignment.Center).offset(y = -((maxHeight - 130.dp) * .165f))
            .padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Txt("What should we build", style, colors.foreground)
            Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
              Txt("in ", style, colors.foreground)
              Box(Modifier.weight(1f, fill = false).heightIn(min = 44.dp).clip(CircleShape)
                .fastClickable(FastPressFeedback.Row, enabled) { open(DraftPanel.Project) }
                .semantics { contentDescription = "Choose project" }, contentAlignment = Alignment.Center) {
                Txt(project ?: "Choose project", style.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.035f).em),
                  colors.foreground, Modifier.drawBehind {
                    drawLine(rule, Offset(0f, this.size.height), Offset(this.size.width, this.size.height), 1.dp.toPx())
                  }, maxLines = 1)
              }
              Txt("?", style, colors.foreground)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.heightIn(min = 44.dp).clip(CircleShape).semantics { contentDescription = "Choose computer" }
              .fastClickable(FastPressFeedback.Row, enabled) { open(DraftPanel.Computer) }.padding(horizontal = 6.dp),
              Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
              Icon(computerIcon(computer.orEmpty()), colors.foregroundMuted, 15.dp)
              Txt(computer?.let { "on $it" } ?: "Choose computer", Fast.type.body.copy(fontSize = 15.sp),
                colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 1)
              Icon(Glyphs.ChevronRight, colors.foregroundMuted, 14.dp)
            }
          } else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Selector(FolderIcon, project ?: "Choose project", enabled) { open(DraftPanel.Project) }
            Selector(computerIcon(computer.orEmpty()), computer ?: "Choose computer", enabled) { open(DraftPanel.Computer) }
          }
        }
        Column(Modifier.widthIn(max = Fast.size.readableMaxWidth).fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 4.dp)) {
          composer()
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
private fun Selector(icon: Glyph, label: String, enabled: Boolean, click: () -> Unit) {
  val color = Fast.colors.foregroundMuted
  Row(Modifier.heightIn(min = 44.dp).clip(CircleShape).fastClickable(FastPressFeedback.Row, enabled, click),
    Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
    Icon(icon, color, 16.dp, strokeWidth = 1.75f)
    Txt(label, Fast.type.footnote.copy(fontSize = 14.sp), color, Modifier.widthIn(max = 190.dp), maxLines = 1)
    Icon(Glyphs.ChevronDown, color, 14.dp)
  }
}

internal fun resistedDrag(distance: Float, threshold: Float) =
  if (distance <= threshold) distance else threshold + (distance - threshold) * .22f

@Composable
internal fun QuickComposeSheet(
  project: String, enabled: Boolean, onProject: () -> Unit, onFull: () -> Unit,
  onBack: () -> Unit, composer: @Composable () -> Unit,
) {
  val threshold = with(LocalDensity.current) { 76.dp.toPx() }
  var drag by remember { mutableFloatStateOf(0f) }
  val settle = remember { Animatable(0f) }
  var expanding by remember { mutableStateOf(false) }
  var space by remember { mutableFloatStateOf(0f) }
  val pull = rememberDraggableState { drag = (drag - it).coerceAtLeast(0f) }
  LaunchedEffect(expanding) {
    if (expanding) {
      settle.animateTo((space - resistedDrag(drag, threshold)).coerceAtLeast(0f), FastMotion.spec(FastMotion.NAV))
      onFull()
    }
  }
  FastSheet(true, onBack) {
    Layout(modifier = Modifier.fillMaxWidth(), content = {
      Box(Modifier.fillMaxWidth().draggable(pull, Orientation.Vertical, enabled = !expanding,
        onDragStopped = {
          if (drag >= threshold) expanding = true else {
            settle.snapTo(resistedDrag(drag, threshold))
            drag = 0f
            settle.animateTo(0f, FastMotion.spec(FastMotion.CONTROL))
          }
        }).height(52.dp).padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          ToolbarButton(Glyphs.Close, "Close and keep the draft", onBack)
          Row(Modifier.weight(1f).height(44.dp).clip(CircleShape).fastClickable(FastPressFeedback.Row, enabled, onProject),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Txt(project, FastDesign.threadTitle.copy(fontSize = 17.sp), Fast.colors.foreground,
              Modifier.weight(1f, fill = false), maxLines = 1)
            Icon(Glyphs.ChevronDown, Fast.colors.foregroundMuted, 16.dp)
          }
          ToolbarButton(expand, "Open the whole page", { expanding = true })
        }
      }
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = if (maxWidth <= 355.dp) 14.dp else 20.dp).padding(bottom = 12.dp)) {
          composer()
        }
      }
    }) { children, constraints ->
      val overlap = 13.dp.roundToPx()
      val header = children[0].measure(constraints.copy(minHeight = 0))
      val body = children[1].measure(constraints.copy(minHeight = 0,
        maxHeight = (constraints.maxHeight - header.height + overlap).coerceAtLeast(0)))
      val height = (header.height + body.height - overlap).coerceAtLeast(0)
      space = (constraints.maxHeight - height - 4.dp.roundToPx()).coerceAtLeast(0).toFloat()
      val extra = (resistedDrag(drag, threshold) + settle.value).coerceIn(0f, space).roundToInt()
      layout(constraints.maxWidth, height + extra) {
        header.place(0, -overlap)
        body.place(0, height + extra - body.height)
      }
    }
  }
}

@Composable
internal fun DraftCapsule(
  field: TextFieldState, focus: FocusRequester, enabled: Boolean, full: Boolean,
  driver: String, modes: UsageModes, modelLabel: String, onModel: () -> Unit, onPlus: () -> Unit,
  dictate: (() -> Unit)?, action: String?, canSend: Boolean, send: () -> Unit,
) {
  val colors = Fast.colors
  val shape = RoundedCornerShape(FastGeometry.composerRadius)
  Row(Modifier.fillMaxWidth().heightIn(min = FastGeometry.composerHeight)
    .then(if (full) Modifier.glassSurface(GlassStyle.Composer, FastGeometry.composerRadius, stretch = true)
      else Modifier.background(colors.choice, shape))
    .clip(shape).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(44.dp).clip(CircleShape).fastClickable(FastPressFeedback.Circle, enabled, onPlus)
      .semantics { contentDescription = "Add or change options" }, contentAlignment = Alignment.Center) {
      Icon(Glyphs.Plus, colors.foreground, 23.dp)
    }
    val style = Fast.type.body.copy(fontSize = 16.sp, lineHeight = 21.sp, color = colors.foreground)
    BasicTextField(
      state = field, enabled = enabled, modifier = Modifier.weight(1f).focusRequester(focus).padding(horizontal = 3.dp, vertical = 6.dp),
      textStyle = style, cursorBrush = Fast.theme.cursorBrush,
      lineLimits = TextFieldLineLimits.MultiLine(1, if (full) Fast.size.composerMaxLines else 4),
      keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
      decorator = { inner ->
        Box {
          if (field.text.isEmpty()) Txt("Ask anything", style.copy(color = colors.glassMuted), colors.glassMuted, maxLines = 1)
          inner()
        }
      },
    )
    Box(Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp).clip(CircleShape)
      .fastClickable(FastPressFeedback.Circle, enabled, onModel).semantics { contentDescription = modes.label(modelLabel) },
      contentAlignment = Alignment.Center) {
      if (driver.isEmpty()) Icon(Glyphs.Robot, colors.foreground, 20.dp) else ModelMark(driver, modes)
    }
    if (action != null || dictate != null) {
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
