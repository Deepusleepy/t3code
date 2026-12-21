package dev.deepu.fast.app

import android.app.Application
import android.content.ComponentCallbacks2
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class FastApp : Application() {
  lateinit var core: T3Core
    private set

  lateinit var activities: StartedActivities
    private set

  lateinit var pairings: Pairings
    private set

  private var network: NetworkMonitor? = null

  override fun onCreate() {
    super.onCreate()
    val core = CoreFactory.create(this)
    this.core = core
    pairings = Pairings(core, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    activities = StartedActivities(core::lifecycle).also(::registerActivityLifecycleCallbacks)
    if (BuildConfig.DEFAULT_CLIENT == "real") network = NetworkMonitor.install(this, core::network)
    core.start()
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
