package dev.deepu.fast.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.deepu.fast.app.design.FastGeometry
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon

@Composable
internal fun appBarTop() = WindowInsets.statusBars.union(WindowInsets.displayCutout).asPaddingValues().calculateTopPadding()

internal val LocalDockPadding = compositionLocalOf { 0.dp }
internal val LocalBarButtons = compositionLocalOf { false }

private class BarRegistration(
  private val host: BarHost,
  val overlay: Boolean,
  render: @Composable () -> Unit,
  locals: CompositionLocalContext,
) : RememberObserver {
  val render = mutableStateOf(render)
  val locals = mutableStateOf(locals)

  init {
    host.bars.add(this)
  }

  override fun onRemembered() {
    if (this !in host.bars) host.bars.add(this)
  }

  override fun onForgotten() {
    host.bars.remove(this)
  }

  override fun onAbandoned() {
    host.bars.remove(this)
  }
}

private class BarHost(val view: android.view.View) {
  val bars = mutableStateListOf<BarRegistration>()
}

private val LocalBarHost = compositionLocalOf<BarHost?> { null }

@Composable
private fun BarSlot(entry: BarRegistration) {
  val backdrop = LocalGlassBackdrop.current
  val solid = if (!entry.overlay) Fast.colors.screen else null
  val render = entry.render.value
  CompositionLocalProvider(entry.locals.value) {
    CompositionLocalProvider(
      LocalGlassBackdrop provides backdrop,
      LocalSolidGlassBackdrop provides solid,
      LocalBarHost provides null,
    ) { render() }
  }
}

@Composable
internal fun PageBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
  val view = LocalView.current
  val host = remember(view) { BarHost(view) }
  val inherited = LocalGlassBackdrop.current
  val source = inherited ?: rememberGlassBackdrop()
  CompositionLocalProvider(LocalGlassBackdrop provides source) {
    Box(modifier.fillMaxSize()) {
      Backdrop(source) {
        CompositionLocalProvider(LocalBarHost provides host, content = content)
      }
      host.bars.forEach { entry -> key(entry) { BarSlot(entry) } }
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
    Layout(
      modifier = modifier.fillMaxWidth().padding(top = top).height(height).padding(horizontal = 12.dp),
      content = {
        CompositionLocalProvider(LocalBarButtons provides true) {
          Box { if (onBack != null) IconButton(Glyphs.ChevronLeft, "Back", onBack) }
          GlassBlurBand(GlassStyle.Control) { band ->
            Row(band, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
          }
        }
        Column(
          if (onTitle == null) Modifier else Modifier.heightIn(min = 44.dp).tap(onClick = onTitle),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center,
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Txt(title, Fast.type.appBarTitle, Fast.colors.headerForeground, Modifier.weight(1f, fill = false), maxLines = 1)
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
  PageBar(top + height, bar = bar)
}

@Composable
internal fun PageBar(height: Dp, overlay: Boolean = false, bar: @Composable () -> Unit): Dp {
  val host = LocalBarHost.current
  if (host == null || host.view !== LocalView.current || LocalGlassBackdrop.current != null) {
    bar()
    return 0.dp
  } else {
    if (!overlay) Spacer(Modifier.fillMaxWidth().height(height))
    val locals = currentCompositionLocalContext
    val entry = remember(host, overlay) { BarRegistration(host, overlay, bar, locals) }
    entry.render.value = bar
    if (entry.locals.value != locals) entry.locals.value = locals
    return if (overlay) height else 0.dp
  }
}

@Composable
@NonRestartableComposable
internal fun PageOverlay(content: @Composable () -> Unit) {
  PageBar(0.dp, overlay = true, bar = content)
}

@Composable
@NonRestartableComposable
internal fun PageScaffold(
  title: String,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  actions: @Composable RowScope.() -> Unit = {},
  content: @Composable ColumnScope.() -> Unit,
) {
  Column(modifier.fillMaxSize()) {
    AppBar(title, subtitle, onBack, actions = actions)
    Column(Modifier.weight(1f).fillMaxWidth().navigationBarsPadding(), content = content)
  }
}

@Composable
internal fun SheetScaffold(
  title: String,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
  visible: Boolean = true,
  closeLabel: String = "Close",
  secure: Boolean = false,
  content: @Composable ColumnScope.() -> Unit,
) {
  FastSheet(visible, onDismiss, modifier, secure) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt(title, Fast.type.headlineBold, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
      CompositionLocalProvider(LocalBarButtons provides true) {
        IconButton(Glyphs.Close, closeLabel, onDismiss)
      }
    }
    content()
  }
}

@Composable
internal fun SettingsCard(
  modifier: Modifier = Modifier,
  header: String? = null,
  footer: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) = dev.deepu.fast.app.settings.SettingsGroupCard(modifier, header, footer, content)
