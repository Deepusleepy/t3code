package dev.deepu.fast.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.deepu.fast.app.design.FastGeometry
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

@Composable
internal fun appBarTop() = WindowInsets.statusBars.union(WindowInsets.displayCutout).asPaddingValues().calculateTopPadding()

internal val LocalBarButtons = compositionLocalOf { false }

private class BarHost(val view: android.view.View) {
  val bars = mutableStateListOf<@Composable () -> Unit>()
}

private val LocalBarHost = compositionLocalOf<BarHost?> { null }

@Composable
internal fun PageBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
  val view = LocalView.current
  val host = remember(view) { BarHost(view) }
  val inherited = LocalGlassBackdrop.current
  val source = inherited ?: rememberGlassBackdrop()
  CompositionLocalProvider(LocalGlassBackdrop provides source) {
    FastSheetHost(modifier) { sheet ->
      Backdrop(source, capture = inherited != null || sheet || host.bars.isNotEmpty()) {
        CompositionLocalProvider(LocalBarHost provides host, content = content)
      }
      host.bars.forEach { bar -> key(bar) { bar() } }
    }
  }
}

@Composable
fun AppBar(
  title: String,
  subtitle: String?,
  onBack: (() -> Unit)?,
  modifier: Modifier = Modifier,
  subtitleAccent: Boolean = false,
  onTitle: (() -> Unit)? = null,
  actions: @Composable RowScope.() -> Unit = {},
) {
  val top = appBarTop()
  val height = FastGeometry.threadHeader
  val bar: @Composable () -> Unit = {
    GlassBlurBand(GlassStyle.Control) { band ->
      Layout(
        modifier = modifier.fillMaxWidth().padding(top = top).height(height).padding(horizontal = 12.dp).then(band),
        content = {
          CompositionLocalProvider(LocalBarButtons provides true) {
            Box { if (onBack != null) IconButton(Glyphs.ChevronLeft, "Back", onBack) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
          }
          Column(
            if (onTitle == null) Modifier else Modifier.heightIn(min = 44.dp).tap(onClick = onTitle),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
          ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
              val style = Fast.type.secondaryHeader.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.025f).em)
              Txt(title, style, Fast.colors.headerForeground, Modifier.weight(1f, fill = false), maxLines = 1)
              if (onTitle != null) Icon(Glyphs.ChevronDown, Fast.colors.iconMuted, 14.dp)
            }
            if (!subtitle.isNullOrEmpty()) {
              Txt(subtitle, Fast.type.label, if (subtitleAccent) Fast.colors.primaryText else Fast.colors.foregroundMuted, maxLines = 1)
            }
          }
        },
      ) { children, constraints ->
        val loose = constraints.copy(minHeight = 0, minWidth = 0)
        val start = children[0].measure(loose)
        val end = children[1].measure(loose.copy(maxWidth = (loose.maxWidth - start.width).coerceAtLeast(0)))
        val reserve = maxOf(start.width, end.width) + 8.dp.roundToPx()
        val center = children[2].measure(loose.copy(maxWidth = (loose.maxWidth - 2 * reserve).coerceAtLeast(0)))
        layout(constraints.maxWidth, constraints.maxHeight) {
          start.placeRelative(0, (height.roundToPx() - start.height) / 2)
          end.placeRelative(constraints.maxWidth - end.width, (height.roundToPx() - end.height) / 2)
          center.placeRelative((constraints.maxWidth - center.width) / 2, (height.roundToPx() - center.height) / 2)
        }
      }
    }
  }
  PageBar(top + height, bar)
}

@Composable
internal fun PageBar(height: androidx.compose.ui.unit.Dp, bar: @Composable () -> Unit) {
  val host = LocalBarHost.current
  if (host == null || host.view !== LocalView.current || LocalGlassBackdrop.current != null) {
    bar()
  } else {
    Spacer(Modifier.fillMaxWidth().height(height))
    val locals = currentCompositionLocalContext
    val current by rememberUpdatedState(bar)
    val context by rememberUpdatedState(locals)
    DisposableEffect(host) {
      val render: @Composable () -> Unit = {
        val backdrop = LocalGlassBackdrop.current
        CompositionLocalProvider(context) {
          CompositionLocalProvider(LocalGlassBackdrop provides backdrop, LocalBarHost provides null) { current() }
        }
      }
      host.bars.add(render)
      onDispose { host.bars.remove(render) }
    }
  }
}
