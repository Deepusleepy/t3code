package dev.deepu.fast.app.debug

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.Txt
import kotlin.math.roundToInt

internal val models = listOf(
  "claude" to "Opus", "codex" to "GPT-5", "gemini" to "Gemini Pro",
  "cursor" to "Composer", "kiro" to "Auto", "grok" to "Grok",
)

private const val StarPath = "M12 3l2.9 5.9 6.5 .9 -4.7 4.6 1.1 6.5 -5.8 -3.1 -5.8 3.1 1.1 -6.5 -4.7 -4.6 6.5 -.9z"
private val Star = Glyph(StarPath)
private val Favorite = Glyph(StarPath, true)
private val Bolt = Glyph("M14 2L4 14h7l-1 8 10-13h-7z", true)
private val Ultra = Glyph("M5 12l7-7 7 7 M5 19l7-7 7 7")

@Composable
internal fun ModelPicker(modifier: Modifier, model: Int, short: Boolean, select: (Int) -> Unit) {
  val colors = Fast.colors
  val inset = PanelShape(G.menuInner)
  var fullAccess by remember { mutableStateOf(false) }
  var favorites by remember { mutableStateOf(setOf(0)) }
  Column(
    modifier.glassSurface(GlassStyle.Panel, G.pickerRadius).padding(G.pickerPadding).verticalScroll(rememberScrollState()),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
      models.forEachIndexed { i, (driver, _) ->
        Box(
          Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = driver; selected = i == model }
            .fastClickable(Press.Circle) { select(i) },
          contentAlignment = Alignment.Center,
        ) {
          if (i == model) Spacer(Modifier.size(42.dp).background(colors.choice, CircleShape))
          ProviderMark(driver, size = 23.dp)
        }
      }
    }
    Column {
      val count = if (short) 1 else 2
      repeat(count) { offset ->
        val i = (model + offset) % models.size
        val (driver, name) = models[i]
        val active = i == model
        val starred = i in favorites
        Row(
          Modifier.fillMaxWidth().heightIn(min = G.pickerRowHeight).background(if (active) colors.choice else Color.Transparent, inset),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Row(
            Modifier.weight(1f).heightIn(min = G.pickerRowHeight).semantics { selected = active }
              .fastClickable(Press.Row) { select(i) }.padding(horizontal = 12.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
          ) {
            ProviderMark(driver, size = 20.dp)
            Txt(name, Fast.type.chatRow, colors.foreground, Modifier.weight(1f), maxLines = 1)
            if (active) Icon(Glyphs.Check, colors.foreground, 21.dp, strokeWidth = 2.4f)
          }
          Box(
            Modifier.size(44.dp).semantics { contentDescription = "Favorite $name"; selected = starred }
              .fastClickable(Press.Circle) { favorites = if (starred) favorites - i else favorites + i },
            contentAlignment = Alignment.Center,
          ) { Icon(if (starred) Favorite else Star, colors.glassMuted, 20.dp) }
        }
      }
    }
    Column(Modifier.fillMaxWidth().background(colors.foreground.copy(alpha = 0.055f), inset).padding(horizontal = 3.dp)) {
      Effort()
      Divider()
      Row {
        Mode("Fast", true, Modifier.weight(1f))
        Mode("Ultracode", false, Modifier.weight(1.3f))
      }
      Divider()
      Row(
        Modifier.fillMaxWidth().heightIn(min = G.pickerRowHeight).fastClickable(Press.Row) { fullAccess = !fullAccess }
          .padding(horizontal = 10.dp),
        Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
      ) {
        Txt("Permissions", Fast.type.body, colors.foreground, Modifier.weight(1f), maxLines = 1)
        Txt(if (fullAccess) "Full access" else "Default", Fast.type.footnote, colors.glassMuted)
        Icon(Glyphs.ChevronRight, colors.glassMuted, 16.dp)
      }
    }
  }
}

@Composable
private fun Divider() {
  Spacer(Modifier.padding(horizontal = 10.dp).fillMaxWidth().height(0.65.dp).background(Fast.colors.separator))
}

@Composable
private fun Mode(name: String, fast: Boolean, modifier: Modifier) {
  val colors = Fast.colors
  var on by remember { mutableStateOf(fast) }
  val travel = animateFloatAsState(if (on) 1f else 0f, FastMotion.spec(FastMotion.CONTROL), label = name)
  Row(
    modifier.heightIn(min = G.pickerRowHeight).semantics { role = Role.Switch; stateDescription = if (on) "On" else "Off" }
      .fastClickable(Press.Split) { on = !on }.padding(horizontal = 7.dp),
    Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
  ) {
    Icon(if (fast) Bolt else Ultra, if (!on) colors.glassMuted else if (fast) colors.warningForeground else colors.statusIndigo, 16.dp)
    Txt(name, Fast.type.footnoteMedium, colors.foreground, Modifier.weight(1f), maxLines = 1)
    Canvas(Modifier.size(36.dp, 22.dp)) {
      drawRoundRect(if (on) Color(0xFF34C759) else colors.foreground.copy(alpha = 0.19f), cornerRadius = CornerRadius(center.y))
      drawCircle(Color.White, 9.dp.toPx(), Offset(center.y + travel.value * (size.width - size.height), center.y))
    }
  }
}

@Composable
private fun Effort() {
  val colors = Fast.colors
  val glass = LocalGlass.current.tier.capturesBackdrop
  val names = listOf("Low", "Medium", "High", "Max")
  var step by remember { mutableIntStateOf(2) }
  Column(Modifier.padding(horizontal = 10.dp, vertical = 9.dp), Arrangement.spacedBy(5.dp)) {
    Row {
      Txt("Effort", Fast.type.body, colors.foreground, Modifier.weight(1f))
      Txt(names[step], Fast.type.body, colors.glassMuted)
    }
    Canvas(
      Modifier.fillMaxWidth().height(32.dp).semantics {
        contentDescription = "Effort"
        progressBarRangeInfo = ProgressBarRangeInfo(step.toFloat(), 0f..3f, 2)
        setProgress { step = it.roundToInt().coerceIn(0, 3); true }
      }.pointerInput(Unit) {
        awaitEachGesture {
          var change = awaitFirstDown()
          val inset = 16.dp.toPx()
          while (change.pressed) {
            step = (3f * (change.position.x - inset) / (size.width - inset * 2).coerceAtLeast(1f)).roundToInt().coerceIn(0, 3)
            change.consume()
            change = awaitPointerEvent().changes.first()
          }
        }
      },
    ) {
      val half = 16.dp.toPx()
      val interval = (size.width - 2 * half) / 3
      val thumb = Offset(half + interval * step, center.y)
      val start = Offset(half, center.y)
      drawLine(colors.foreground.copy(alpha = 0.22f), start, Offset(size.width - half, center.y), 5.dp.toPx())
      drawLine(colors.foreground, start, thumb, 5.dp.toPx())
      repeat(4) { drawCircle(colors.glassMuted, 3.dp.toPx(), Offset(half + interval * it, center.y)) }
      val origin = thumb - Offset(half, 12.dp.toPx())
      val bounds = Size(2 * half, 24.dp.toPx())
      val radius = CornerRadius(bounds.height / 2)
      drawRoundRect(Color(0x33000000), origin + Offset(0f, 2.dp.toPx()), bounds, radius)
      if (glass) {
        val gradient = if (colors.isDark) listOf(Color(0x67FFFFFF), Color(0x24FFFFFF), Color(0x34FFFFFF))
          else listOf(Color(0xCFFFFFFF), Color(0x8AFFFFFF), Color(0xA6FFFFFF))
        drawRoundRect(Brush.verticalGradient(gradient), origin, bounds, radius)
        drawRoundRect(Color(0xB3FFFFFF), origin, bounds, radius, style = Stroke(1.dp.toPx()))
      } else drawRoundRect(Color.White, origin, bounds, radius)
    }
  }
}
