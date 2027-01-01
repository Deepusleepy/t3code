package dev.deepu.fast.app.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.theme.Fast
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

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
  val index = step.intValue
  val ink = remember(index, colors, style) {
    if (index == 0) style.copy(color = colors.foregroundMuted)
    else style.copy(brush = object : ShaderBrush() {
      override fun createShader(size: Size): androidx.compose.ui.graphics.Shader {
        val width = size.width * 0.65f
        val x = (size.width + width) * index / (STEPS + 1) - width
        return LinearGradientShader(
          Offset(x, 0f), Offset(x + width, 0f),
          listOf(colors.foregroundMuted, colors.foreground, colors.foreground, colors.foregroundMuted),
        )
      }
    })
  }
  BasicText(text, modifier, style = ink, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}
