package dev.deepu.fast.app.glass

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.util.function.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

enum class GlassTier {
  Off, Tier1Frosted, Tier2Blurred, Tier3Refractive;

  val capturesBackdrop get() = this == Tier2Blurred || this == Tier3Refractive
}

fun resolveGlassTier(
  enabled: Boolean,
  sdk: Int,
  powerSave: Boolean,
  thermalStatus: Int,
  blurEnabled: Boolean,
  highContrast: Boolean,
): GlassTier = when {
  !enabled -> GlassTier.Off
  sdk < 31 || powerSave || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
    !blurEnabled || highContrast -> GlassTier.Tier1Frosted
  sdk < 33 -> GlassTier.Tier2Blurred
  else -> GlassTier.Tier3Refractive
}

@Stable
class GlassEnvironment internal constructor(tier: GlassTier, opaque: Boolean = false) {
  var tier by mutableStateOf(tier)
    internal set
  internal var opaque by mutableStateOf(opaque)

  companion object {
    val Default = GlassEnvironment(GlassTier.Off)
    internal val Frosted = GlassEnvironment(GlassTier.Tier1Frosted)
  }
}

val LocalGlass = compositionLocalOf { GlassEnvironment.Default }

@Composable
fun rememberGlassEnvironment(enabled: Boolean): GlassEnvironment {
  if (!enabled) return GlassEnvironment.Default
  val context = LocalContext.current
  val environment = remember(context) { GlassEnvironment(GlassTier.Tier1Frosted, opaque = true) }
  LaunchedEffect(environment) {
    (context.applicationContext as? dev.deepu.fast.app.FastApp)?.firstFrame?.await()
    withContext(Dispatchers.IO) {
      context.observeGlassTier { tier, opaque ->
        environment.opaque = opaque
        environment.tier = tier
      }
    }
  }
  return environment
}

private suspend fun Context.observeGlassTier(update: (GlassTier, Boolean) -> Unit) {
  val power = getSystemService(PowerManager::class.java) ?: return
  val windows = getSystemService(WindowManager::class.java) ?: return
  val mode = getSystemService(UiModeManager::class.java) ?: return
  val changes = Channel<Unit>(Channel.CONFLATED)
  val saver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      changes.trySend(Unit)
    }
  }
  val thermal = PowerManager.OnThermalStatusChangedListener { changes.trySend(Unit) }
  val text = object : ContentObserver(null) {
    override fun onChange(selfChange: Boolean) {
      changes.trySend(Unit)
    }
  }
  val key = "high_text_contrast_enabled"
  val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
  val cleanup = mutableListOf<() -> Unit>()
  try {
    if (Build.VERSION.SDK_INT >= 31) {
      val blur = Consumer<Boolean> { changes.trySend(Unit) }
      if (Build.VERSION.SDK_INT >= 33) registerReceiver(saver, filter, Context.RECEIVER_NOT_EXPORTED)
      else registerReceiver(saver, filter)
      cleanup.add { unregisterReceiver(saver) }
      try {
        power.addThermalStatusListener(mainExecutor, thermal)
      } catch (_: RuntimeException) {
        update(GlassTier.Tier1Frosted, true)
        return
      }
      cleanup.add { power.removeThermalStatusListener(thermal) }
      windows.addCrossWindowBlurEnabledListener(mainExecutor, blur)
      cleanup.add { windows.removeCrossWindowBlurEnabledListener(blur) }
    }
    contentResolver.registerContentObserver(Settings.Secure.getUriFor(key), false, text)
    cleanup.add { contentResolver.unregisterContentObserver(text) }
    if (Build.VERSION.SDK_INT >= 34) {
      val contrast = UiModeManager.ContrastChangeListener { changes.trySend(Unit) }
      mode.addContrastChangeListener(mainExecutor, contrast)
      cleanup.add { mode.removeContrastChangeListener(contrast) }
    }
    changes.trySend(Unit)
    for (change in changes) {
      val highContrast = (Build.VERSION.SDK_INT >= 34 && mode.contrast >= 0.5f) ||
        Settings.Secure.getInt(contentResolver, key, 0) == 1
      val blurEnabled = Build.VERSION.SDK_INT < 31 || windows.isCrossWindowBlurEnabled
      val tier = resolveGlassTier(
        true, Build.VERSION.SDK_INT, power.isPowerSaveMode, power.currentThermalStatus,
        blurEnabled, highContrast,
      )
      update(
        if (tier == GlassTier.Tier3Refractive && Build.VERSION.SDK_INT >= 33 && !GlassLens.available) {
          GlassTier.Tier2Blurred
        } else tier,
        highContrast || !blurEnabled,
      )
    }
  } catch (_: SecurityException) {
    update(GlassTier.Tier1Frosted, true)
  } finally {
    cleanup.forEach { runCatching { it() } }
    changes.close()
  }
}
