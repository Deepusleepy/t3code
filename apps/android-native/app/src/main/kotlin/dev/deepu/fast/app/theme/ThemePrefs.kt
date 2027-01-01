package dev.deepu.fast.app.theme

import android.app.UiModeManager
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
  private var pending: MutableList<(T) -> T>? = mutableListOf()
  private lateinit var storage: SharedPreferences
  val state = current.asStateFlow()

  val restoration = scope.launch(io) {
    firstFrame?.await()
    storage = context.applicationContext.getSharedPreferences(file, Context.MODE_PRIVATE)
    val saved = read(storage.all)
    synchronized(this@DevicePrefs) {
      val changes = checkNotNull(pending)
      pending = null
      current.value = changes.fold(saved) { value, change -> change(value) }
      if (changes.isNotEmpty()) save()
    }
  }

  @Synchronized
  open fun update(change: (T) -> T) {
    current.value = change(current.value)
    val queue = pending
    if (queue != null) queue.add(change) else save()
  }

  private fun save() {
    val value = current.value
    scope.launch(io) {
      if (value == current.value) storage.edit().apply { write(value) }.commit()
    }
  }
}

internal fun Map<String, *>.defaultOn(key: String) = !containsKey(key) || this[key] == true

internal class DevicePreferences private constructor(private val app: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val firstFrame = (app as? FastApp)?.firstFrame
  val tabs by lazy { TabLayoutPrefs() }
  val appearance = AppearancePrefs(app, scope, firstFrame)
  val experiments by lazy { ExperimentalPrefs(app, scope, firstFrame) }

  init {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) scope.launch {
      appearance.restoration.join()
      val manager = app.getSystemService(UiModeManager::class.java) ?: return@launch
      appearance.state.map { it.mode }.distinctUntilChanged().collect { mode ->
        manager.setApplicationNightMode(when (mode) {
          ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
          ThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
          ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
        })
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
