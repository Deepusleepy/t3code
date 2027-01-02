package dev.deepu.fast.app.thread

import dev.deepu.fast.app.ui.LocalTicker
import dev.deepu.fast.app.ui.Format
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.Txt

internal class HeaderAnchors {
  var title by mutableStateOf(51.dp)
  var actions by mutableStateOf(50.dp)
}

@Composable
internal fun ThreadHeaderBar(
  title: String,
  subtitle: String?,
  progress: () -> Float,
  expanded: Boolean,
  onBack: () -> Unit,
  onDetails: () -> Unit,
  onActions: () -> Unit,
  startedAt: Long? = null,
  anchors: HeaderAnchors? = null,
  pull: Modifier = Modifier,
) {
  dev.deepu.fast.app.ui.countComposition("ThreadHeaderBar")
  val colors = Fast.colors
  val density = LocalDensity.current
  fun Modifier.anchor(update: (Dp) -> Unit) = onGloballyPositioned {
    update(with(density) { (it.positionInRoot().y + it.size.height).toDp() })
  }
  val muted = if (!colors.isDark && LocalGlass.current.tier.capturesBackdrop) colors.glassMuted else colors.foregroundMuted
  GlassBlurBand(GlassStyle.Control) { band ->
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
      .heightIn(min = G.threadHeader).then(band), contentAlignment = Alignment.Center) {
      @Composable
      fun circle(label: String, glyph: Glyph, alignment: Alignment, click: () -> Unit) {
        Box(Modifier.align(alignment).padding(horizontal = G.threadInset).size(G.toolbarCircle)
          .then(if (glyph == Glyphs.Dots) Modifier.anchor { anchors?.actions = it } else Modifier)
          .glassSurface(GlassStyle.Control, G.toolbarCircle / 2).clip(CircleShape)
          .semantics { contentDescription = label }.fastClickable(FastPressFeedback.Circle, onClick = click),
          contentAlignment = Alignment.Center) {
          Icon(glyph, colors.headerForeground, if (glyph == Glyphs.Dots) 22.dp else 28.dp, strokeWidth = 2.4f)
        }
      }
      circle("Back", Glyphs.ChevronLeft, Alignment.CenterStart, onBack)
      Column(Modifier.padding(horizontal = G.titleReserve / 2).heightIn(min = 48.dp)
        .semantics { contentDescription = if (expanded) "Close details" else "Open thread details for $title" }
        .then(pull)
        .padding(vertical = 1.dp).heightIn(min = G.threadTitleHeight).anchor { anchors?.title = it }
        .glassSurface(GlassStyle.Control, 50.dp).clip(CircleShape)
        .fastClickable(FastPressFeedback.Row, onClick = onDetails)
        .padding(horizontal = G.threadTitlePadding, vertical = 3.dp),
        Arrangement.spacedBy(1.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
          Txt(title, FastDesign.threadTitle, colors.headerForeground, Modifier.weight(1f, false), maxLines = 1)
          Icon(Glyphs.ChevronDown, muted, 15.dp, Modifier.graphicsLayer { rotationZ = 180f * progress() })
        }
        if (!subtitle.isNullOrBlank()) HeaderStatus(subtitle, startedAt, muted)
      }
      circle("Thread actions", Glyphs.Dots, Alignment.CenterEnd, onActions)
    }
  }
}

@Composable
@NonRestartableComposable
private fun HeaderStatus(subtitle: String, startedAt: Long?, color: androidx.compose.ui.graphics.Color) {
  val text = if (startedAt == null) subtitle else "$subtitle · " + Format.elapsed(startedAt, LocalTicker.current.now.value)
  Txt(text, FastDesign.threadStatus, color, maxLines = 1)
}
