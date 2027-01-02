package dev.deepu.fast.app.search

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.ValueField

private class SearchReveal(val progress: Float) : Shape {
  override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
    val left = size.width * .82f * (1f - progress)
    return Outline.Rounded(RoundRect(left, 0f, size.width, size.height, CornerRadius(size.height / 2f)))
  }
}

@Composable
internal fun searchProgress(open: Boolean, onClosed: () -> Unit = {}): State<Float> =
  animateFloatAsState(if (open) 1f else 0f, tween(160, easing = FastMotion.provider), label = "Search") {
    if (it == 0f) onClosed()
  }

@Composable
internal fun GlassSearchBar(
  query: String,
  change: (String) -> Unit,
  label: String,
  open: Boolean,
  progress: State<Float>,
  close: () -> Unit,
  modifier: Modifier = Modifier,
  shown: Boolean = true,
  paddedAnchor: Boolean = false,
  submit: (() -> Unit)? = null,
  accessory: (@Composable () -> Unit)? = null,
) {
  val focus = remember { FocusRequester() }
  val manager = LocalFocusManager.current
  val colors = Fast.colors
  BackHandler(open && shown, onBack = close)
  LaunchedEffect(open, shown) {
    if (shown) {
      if (open) focus.requestFocus() else manager.clearFocus()
    }
  }
  val compact = LocalConfiguration.current.screenWidthDp < 360
  val target = if (compact) 48.dp else 44.dp
  val margin = (target - 44.dp) / 2
  val inset = if (paddedAnchor) 2.dp - margin else 0.dp
  GlassBlurBand(GlassStyle.Control) { band ->
    Row(modifier.fillMaxWidth().padding(horizontal = inset).height(48.dp).then(band),
      Arrangement.spacedBy(8.dp - margin), Alignment.CenterVertically) {
      Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
        Box(Modifier.fillMaxWidth().height(48.dp).graphicsLayer {
          transformOrigin = TransformOrigin(1f, 0.5f)
          alpha = progress.value
          clip = alpha < 1f
          if (clip) shape = SearchReveal(alpha)
        }, contentAlignment = Alignment.Center) {
          Spacer(Modifier.fillMaxWidth().height(44.dp).glassSurface(GlassStyle.Control, 22.dp, colors.control, stretch = true))
          Row(Modifier.fillMaxSize().graphicsLayer { clip = true }.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ValueField(query, change, Modifier.weight(1f).fillMaxHeight().focusRequester(focus).semantics { contentDescription = label },
              textStyle = Fast.type.body.copy(color = colors.foreground), cursorBrush = SolidColor(colors.primaryText),
              keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
              onKeyboardAction = { if (submit != null) submit() else manager.clearFocus() },
              decorator = { input ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                  if (query.isEmpty()) Txt(label, Fast.type.body, colors.foregroundMuted, maxLines = 1)
                  input()
                }
              })
            if (query.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", {
              change("")
              focus.requestFocus()
            }, Modifier.width(48.dp), iconSize = 16.dp)
            accessory?.invoke()
          }
        }
      }
      Box(Modifier.size(target)
        .fastClickable(FastPressFeedback.Circle, onClick = close).semantics { contentDescription = "Close search" },
        contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(44.dp).glassSurface(GlassStyle.Control, 22.dp, colors.control))
        Icon(Glyphs.Close, colors.foreground, 18.dp)
      }
    }
  }
}
