package dev.deepu.fast.app.ui

import android.database.ContentObserver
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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

private const val STEPS = 24
private const val STEP_MS = 45L
private const val PAUSE_MS = 450L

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
  val stops = remember(colors.foregroundMuted, colors.foreground) {
    listOf(colors.foregroundMuted, colors.foreground, colors.foreground, colors.foregroundMuted)
  }
  val ink = remember(index, stops, style) {
    if (index == 0) style.copy(color = colors.foregroundMuted)
    else {
      val t = index.toFloat() / (STEPS + 1)
      val eased = t * t * (3f - 2f * t)
      style.copy(brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
          val width = (size.width * 0.65f).coerceAtLeast(1f)
          val x = (size.width + width) * eased - width
          return LinearGradientShader(Offset(x, 0f), Offset(x + width, 0f), stops)
        }
      })
    }
  }
  BasicText(text, modifier, style = ink, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}
