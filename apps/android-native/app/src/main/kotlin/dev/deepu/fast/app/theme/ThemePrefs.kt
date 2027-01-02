package dev.deepu.fast.app.theme

import android.app.UiModeManager
import dev.deepu.fast.app.notify.NotificationPrefs
import dev.deepu.fast.app.reportFailure
import kotlinx.coroutines.CancellationException
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.compositionLocalOf
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.palette.TabLayoutPrefs
import dev.deepu.fast.app.labs.ExperimentalPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private inline fun <T> preferenceOrNull(read: () -> T): T? = try {
  read()
} catch (cancelled: CancellationException) {
  throw cancelled
} catch (failure: Exception) {
  android.util.Log.w("Preferences", "Device preferences unavailable", failure)
  null
}

internal open class DevicePrefs<T>(
  context: Context,
  file: String,
  default: T,
  private val scope: CoroutineScope,
  firstFrame: Deferred<Unit>?,
  read: (Map<String, *>) -> T,
  private val write: SharedPreferences.Editor.(T) -> Unit,
) {
  private val io = Dispatchers.IO.limitedParallelism(1)
  private val current = MutableStateFlow(default)
  private var dirty = false
  private var draining = false
  private var pending: MutableList<(T) -> T>? = mutableListOf()
  private var storage: SharedPreferences? = null
  val state = current.asStateFlow()

  val restoration = scope.launch(io) {
    firstFrame?.await()
    val saved = preferenceOrNull {
      val prefs = context.applicationContext.getSharedPreferences(file, Context.MODE_PRIVATE)
      read(prefs.all).also { storage = prefs }
    } ?: default
    synchronized(this@DevicePrefs) {
      val changes = checkNotNull(pending)
      pending = null
      val resolved = changes.fold(saved) { value, change -> change(value) }
      current.value = resolved
      if (changes.isNotEmpty() && resolved != saved) save(resolved)
    }
  }

  @Synchronized
  open fun update(change: (T) -> T) {
    val before = current.value
    val next = change(before)
    val queue = pending
    if (queue != null) {
      current.value = next
      queue.add(change)
    } else if (next != before) {
      current.value = next
      save(next)
    }
  }

  private fun save(value: T) {
    dirty = true
    if (draining) return
    draining = true
    scope.launch(io) {
      while (true) {
        val latest = synchronized(this@DevicePrefs) {
          if (!dirty) {
            draining = false
            return@launch
          }
          dirty = false
          current.value
        }
        preferenceOrNull { storage?.edit()?.apply { write(latest) }?.commit() }
      }
    }
  }
}

internal fun Map<String, *>.defaultOn(key: String) = !containsKey(key) || this[key] == true

internal class DevicePreferences private constructor(private val app: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + reportFailure)
  private val firstFrame = (app as? FastApp)?.firstFrame
  val notifications = MutableStateFlow<NotificationPrefs?>(null)
  val tabs by lazy { TabLayoutPrefs() }
  val appearance = AppearancePrefs(app, scope, firstFrame)
  val experiments by lazy { ExperimentalPrefs(app, scope, firstFrame) }

  init {
    scope.launch {
      firstFrame?.await()
      notifications.value = preferenceOrNull { NotificationPrefs(app) }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) scope.launch {
      appearance.restoration.join()
      val manager = preferenceOrNull { app.getSystemService(UiModeManager::class.java) } ?: return@launch
      appearance.state.map { it.mode }.distinctUntilChanged().collect { mode ->
        preferenceOrNull {
          manager.setApplicationNightMode(when (mode) {
            ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
            ThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
          })
        }
      }
    }
  }

  companion object {
    @Volatile private var instance: DevicePreferences? = null

    fun get(context: Context): DevicePreferences {
      val app = context.applicationContext
      instance?.takeIf { it.app === app }?.let { return it }
      return synchronized(this) {
        instance?.takeIf { it.app === app } ?: DevicePreferences(app).also { instance = it }
      }
    }
  }
}

val LocalLiquidGlassEnabled = compositionLocalOf { true }
