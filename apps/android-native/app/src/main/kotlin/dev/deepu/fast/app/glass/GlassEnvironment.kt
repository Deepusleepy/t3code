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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.FastApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

enum class GlassTier {
  Off, Tier1Frosted, Tier2Blurred, Tier3Refractive;

  val refractive get() = this == Tier3Refractive && Build.VERSION.SDK_INT >= 33
  val capturesBackdrop get() = this == Tier2Blurred || this == Tier3Refractive
}

fun resolveGlassTier(
  enabled: Boolean,
  sdk: Int,
  highContrast: Boolean = false,
  reducedTransparency: Boolean = false,
  powerSave: Boolean = false,
  thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
): GlassTier = when {
  !enabled -> GlassTier.Off
  sdk < 31 || highContrast || reducedTransparency || powerSave ||
    thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> GlassTier.Tier1Frosted
  sdk < 33 -> GlassTier.Tier2Blurred
  else -> GlassTier.Tier3Refractive
}

@Stable
class GlassEnvironment internal constructor(tier: GlassTier) {
  private var requested by mutableStateOf(tier)
  var tier: GlassTier
    get() = minOf(requested, ceiling)
    internal set(value) { requested = value }

  companion object {
    private var ceiling by mutableStateOf(GlassTier.Tier3Refractive)

    @Synchronized
    internal fun downgrade(failed: GlassTier) {
      ceiling = minOf(ceiling, if (failed == GlassTier.Tier3Refractive) GlassTier.Tier2Blurred else GlassTier.Tier1Frosted)
    }

    val Default = GlassEnvironment(GlassTier.Off)
    internal val Frosted = GlassEnvironment(GlassTier.Tier1Frosted)
  }
}

internal inline fun <T> glassOperation(tier: GlassTier, action: () -> T): T? {
  return try {
    action()
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    GlassEnvironment.downgrade(tier)
    null
  } catch (_: LinkageError) {
    GlassEnvironment.downgrade(tier)
    null
  }
}

val LocalGlass = compositionLocalOf { GlassEnvironment.Default }

@Composable
fun rememberGlassEnvironment(enabled: Boolean, reducedTransparency: Boolean = false): GlassEnvironment {
  if (!enabled) return GlassEnvironment.Default
  if (reducedTransparency || Build.VERSION.SDK_INT < 31) return GlassEnvironment.Frosted
  val appContext = LocalContext.current.applicationContext
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val environment = remember(appContext) { GlassEnvironment(GlassTier.Tier1Frosted) }
  LaunchedEffect(environment, lifecycle) {
    (appContext as? FastApp)?.firstFrame?.await()
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      withContext(Dispatchers.IO) { appContext.observeGlassConditions(environment) }
    }
  }
  return environment
}

private suspend fun Context.observeGlassConditions(environment: GlassEnvironment) {
  val changes = Channel<Unit>(Channel.CONFLATED)
  val observer = object : ContentObserver(null) {
    override fun onChange(selfChange: Boolean) {
      changes.trySend(Unit)
    }
  }
  val contrastKey = "high_text_contrast_enabled"
  val transparencyKey = "accessibility_reduce_transparency"
  val power = getSystemService(PowerManager::class.java)
  val mode = getSystemService(UiModeManager::class.java)
  val cleanup = mutableListOf<() -> Unit>()
  try {
    if (power != null) {
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          changes.trySend(Unit)
        }
      }
      val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
      if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
      else registerReceiver(receiver, filter)
      cleanup.add { unregisterReceiver(receiver) }
      val listener = PowerManager.OnThermalStatusChangedListener { changes.trySend(Unit) }
      runCatching { power.addThermalStatusListener(mainExecutor, listener) }.onSuccess {
        cleanup.add { power.removeThermalStatusListener(listener) }
      }
    }
    contentResolver.registerContentObserver(Settings.Secure.getUriFor(contrastKey), false, observer)
    cleanup.add { contentResolver.unregisterContentObserver(observer) }
    contentResolver.registerContentObserver(Settings.System.getUriFor(transparencyKey), false, observer)
    if (Build.VERSION.SDK_INT >= 34 && mode != null) {
      val listener = UiModeManager.ContrastChangeListener { changes.trySend(Unit) }
      mode.addContrastChangeListener(mainExecutor, listener)
      cleanup.add { mode.removeContrastChangeListener(listener) }
    }
    changes.trySend(Unit)
    for (change in changes) {
      val highContrast = (Build.VERSION.SDK_INT >= 34 && mode != null && mode.contrast >= 0.5f) ||
        Settings.Secure.getInt(contentResolver, contrastKey, 0) == 1
      val reduced = Settings.System.getInt(contentResolver, transparencyKey, 0) == 1
      val tier = resolveGlassTier(
        true, Build.VERSION.SDK_INT, highContrast, reduced,
        powerSave = power?.isPowerSaveMode == true,
        thermalStatus = runCatching { power?.currentThermalStatus }.getOrNull() ?: PowerManager.THERMAL_STATUS_NONE,
      )
      environment.tier = if (Build.VERSION.SDK_INT >= 33 && tier == GlassTier.Tier3Refractive) {
        withContext(Dispatchers.Default) {
          if (GlassLens.prewarm()) tier else GlassTier.Tier2Blurred
        }
      } else tier
    }
  } catch (_: SecurityException) {
    return
  } finally {
    cleanup.forEach { runCatching { it() } }
    changes.close()
  }
}
