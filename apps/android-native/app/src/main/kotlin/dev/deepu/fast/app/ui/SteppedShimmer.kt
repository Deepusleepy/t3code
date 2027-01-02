package dev.deepu.fast.app.ui

import android.database.ContentObserver
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Fast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

private const val STEPS = 12
private const val STEP_MS = 112L
private const val PAUSE_MS = 1450L

private object AnimatorScale {
  private var shared: kotlinx.coroutines.flow.StateFlow<Boolean>? = null

  fun observe(view: View) = shared ?: motionEnabled(view.context.applicationContext.contentResolver)
    .stateIn(CoroutineScope(Dispatchers.Main.immediate), SharingStarted.WhileSubscribed(), false)
    .also { shared = it }
}

private fun motionEnabled(resolver: android.content.ContentResolver) = callbackFlow {
  val setting = Settings.Global.ANIMATOR_DURATION_SCALE
  fun publish() {
    trySend(Settings.Global.getFloat(resolver, setting, 1f) > 0f)
  }
  val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
    override fun onChange(selfChange: Boolean) = publish()
  }
  resolver.registerContentObserver(Settings.Global.getUriFor(setting), false, observer)
  publish()
  awaitClose { resolver.unregisterContentObserver(observer) }
}

private class ShimmerBrush(muted: Color, bright: Color) : ShaderBrush() {
  private val stops = listOf(muted, bright, bright, muted)
  private val matrix = Matrix()
  private var shader: Shader? = null
  private var shaderWidth = 0f
  private var pendingStep = 0

  override fun createShader(size: Size): Shader {
    shaderWidth = size.width
    val band = (size.width * 0.65f).coerceAtLeast(1f)
    return LinearGradientShader(Offset.Zero, Offset(band, 0f), stops).also {
      shader = it
      applyStep(pendingStep, size.width)
    }
  }

  fun applyStep(index: Int, fallbackWidth: Float) {
    pendingStep = index
    val current = shader ?: return
    val width = if (shaderWidth > 0f) shaderWidth else fallbackWidth
    if (index == 0) {
      matrix.setTranslate(-width * 2f - 100f, 0f)
    } else {
      val band = width * 0.65f
      val x = (width + band) * index / (STEPS + 1) - band
      matrix.setTranslate(x, 0f)
    }
    current.setLocalMatrix(matrix)
  }
}

@Composable
fun SteppedShimmer(text: String, style: TextStyle, modifier: Modifier = Modifier, maxLines: Int = 1, active: Boolean = true) {
  val colors = Fast.colors
  if (!active) {
    Txt(text, style, colors.foregroundMuted, modifier, maxLines)
    return
  }
  val view = LocalView.current
  val window = LocalWindowInfo.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val step = remember { mutableIntStateOf(0) }
  LaunchedEffect(view, window, lifecycle) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      AnimatorScale.observe(view).combine(snapshotFlow { window.isWindowFocused }) { enabled, focused ->
        enabled && focused
      }.distinctUntilChanged().collectLatest { running ->
        if (!running) return@collectLatest
        try {
          while (true) {
            for (i in 1..STEPS) {
              if (view.windowVisibility != View.VISIBLE) break
              step.intValue = i
              delay(STEP_MS)
            }
            step.intValue = 0
            delay(PAUSE_MS)
          }
        } finally {
          step.intValue = 0
        }
      }
    }
  }
  val brush = remember(colors.foregroundMuted, colors.foreground) {
    ShimmerBrush(colors.foregroundMuted, colors.foreground)
  }
  val ink = remember(style, brush) { style.copy(brush = brush) }
  BasicText(
    text,
    modifier.drawWithContent {
      brush.applyStep(step.intValue, size.width)
      drawContent()
    },
    style = ink,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
  )
}
