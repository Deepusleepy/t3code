package dev.deepu.fast.app.theme

import dev.deepu.fast.app.settings.AppearancePrefs
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.compositionLocalOf
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.labs.ExperimentalPrefs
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

internal class DevicePreferences private constructor(private val app: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val firstFrame = (app as? FastApp)?.firstFrame
  val appearance = AppearancePrefs(app, scope, firstFrame)
  val experiments by lazy { ExperimentalPrefs(app, scope, firstFrame) }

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
