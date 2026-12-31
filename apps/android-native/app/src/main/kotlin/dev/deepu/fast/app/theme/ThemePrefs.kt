package dev.deepu.fast.app.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.labs.ExperimentalPrefs
import dev.deepu.fast.app.labs.FastLabsPrefs
import dev.deepu.fast.app.labs.LocalFastLabs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

  init {
    scope.launch(io) {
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
  }

  @Synchronized
  fun update(change: (T) -> T) {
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

@Immutable
internal data class ThemePreferences(val liquidGlassEnabled: Boolean = true)

internal class ThemePrefs(context: Context, scope: CoroutineScope, firstFrame: Deferred<Unit>?) :
  DevicePrefs<ThemePreferences>(
    context, "appearance", ThemePreferences(), scope, firstFrame,
    read = { ThemePreferences(it.defaultOn("liquidGlassEnabled")) },
    write = { putBoolean("liquidGlassEnabled", it.liquidGlassEnabled) },
  )

internal class DevicePreferences private constructor(private val app: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val firstFrame = (app as? FastApp)?.firstFrame
  val labs = FastLabsPrefs(app, scope, firstFrame)
  val experiments by lazy { ExperimentalPrefs(app, scope, firstFrame) }
  val theme = ThemePrefs(app, scope, firstFrame)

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

@Composable
internal fun DevicePreferencesProvider(content: @Composable () -> Unit) {
  val prefs = DevicePreferences.get(LocalContext.current)
  val labs by prefs.labs.state.collectAsStateWithLifecycle()
  val appearance by prefs.theme.state.collectAsStateWithLifecycle()
  CompositionLocalProvider(
    LocalFastLabs provides labs,
    LocalLiquidGlassEnabled provides appearance.liquidGlassEnabled,
    content = content,
  )
}

@Composable
fun LiquidGlassRow() {
  val prefs = DevicePreferences.get(LocalContext.current).theme
  PreferenceSwitch("Liquid Glass", LocalLiquidGlassEnabled.current) { enabled ->
    prefs.update { it.copy(liquidGlassEnabled = enabled) }
  }
}
