package dev.deepu.fast.app

import android.app.Application
import android.content.ComponentCallbacks2
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class FastApp : Application() {
  internal val firstFrame = CompletableDeferred<Unit>()
  lateinit var core: T3Core
    private set

  lateinit var activities: StartedActivities
    private set

  val pairings: Pairings by lazy(LazyThreadSafetyMode.NONE) {
    Pairings(core, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
  }

  @Volatile private var network: NetworkMonitor? = null

  override fun onCreate() {
    super.onCreate()
    val core = CoreFactory.create(this)
    this.core = core
    activities = StartedActivities(core::lifecycle).also(::registerActivityLifecycleCallbacks)
    core.start(firstFrame)
    if (BuildConfig.DEFAULT_CLIENT == "real") {
      CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { network = NetworkMonitor.install(this@FastApp, core::network) }
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (!::core.isInitialized) return
    val pressure = memoryPressureFor(level) ?: return
    core.trimMemory(pressure)
  }

  @Deprecated("Deprecated in Java")
  override fun onLowMemory() {
    super.onLowMemory()
    if (::core.isInitialized) core.trimMemory(MemoryPressure.Low)
  }

  internal companion object {
    @Suppress("DEPRECATION")
    fun memoryPressureFor(level: Int): MemoryPressure? =
      when {
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
          level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
          level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> MemoryPressure.Low
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryPressure.Background
        else -> null
      }
  }
}
