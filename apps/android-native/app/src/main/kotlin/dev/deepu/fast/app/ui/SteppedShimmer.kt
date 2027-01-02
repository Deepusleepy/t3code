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
import androidx.compose.runtime.mutableFloatStateOf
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

private const val SWEEP_MS = 1_100L
private const val FRAME_MS = 33L
private const val PAUSE_MS = 450L
private const val SWEEP_STEPS = (SWEEP_MS / FRAME_MS).toInt()

private object AnimatorScale {
  private var owner: java.lang.ref.WeakReference<android.content.ContentResolver>? = null
  private var shared: StateFlow<Boolean>? = null

  fun current(view: View): Boolean =
    Settings.Global.getFloat(view.context.applicationContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

  fun observe(view: View): StateFlow<Boolean> {
    val resolver = view.context.applicationContext.contentResolver
    val existing = shared
    if (existing != null && owner?.get() === resolver) return existing
    return motionEnabled(resolver)
      .stateIn(CoroutineScope(Dispatchers.Main.immediate), SharingStarted.WhileSubscribed(), current(view))
      .also {
        owner = java.lang.ref.WeakReference(resolver)
        shared = it
      }
  }
}

internal fun observeMotionEnabled(view: View): StateFlow<Boolean> = AnimatorScale.observe(view)

internal fun isMotionEnabledNow(view: View): Boolean = AnimatorScale.current(view)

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
  private var pendingProgress = -1f

  override fun createShader(size: Size): Shader {
    shaderWidth = size.width
    val band = (size.width * 0.65f).coerceAtLeast(1f)
    return LinearGradientShader(Offset.Zero, Offset(band, 0f), stops).also {
      shader = it
      applyProgress(pendingProgress, size.width)
    }
  }

  fun applyProgress(progress: Float, fallbackWidth: Float) {
    pendingProgress = progress
    val current = shader ?: return
    val width = if (shaderWidth > 0f) shaderWidth else fallbackWidth
    if (progress < 0f) {
      matrix.setTranslate(-width * 2f - 100f, 0f)
    } else {
      val band = width * 0.65f
      val x = (width + band) * progress - band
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
  val progress = remember { mutableFloatStateOf(-1f) }
  LaunchedEffect(view, window, lifecycle) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      AnimatorScale.observe(view).combine(snapshotFlow { window.isWindowFocused }) { enabled, focused ->
        enabled && focused
      }.distinctUntilChanged().collectLatest { running ->
        if (!running) return@collectLatest
        try {
          while (true) {
            for (i in 0..SWEEP_STEPS) {
              if (view.windowVisibility != View.VISIBLE) break
              val t = i.toFloat() / SWEEP_STEPS
              progress.floatValue = t * t * (3f - 2f * t)
              delay(FRAME_MS)
            }
            progress.floatValue = -1f
            delay(PAUSE_MS)
          }
        } finally {
          progress.floatValue = -1f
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
      brush.applyProgress(progress.floatValue, size.width)
      drawContent()
    },
    style = ink,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
  )
}
