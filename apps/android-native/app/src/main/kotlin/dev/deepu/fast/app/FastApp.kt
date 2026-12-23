package dev.deepu.fast.app

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import dev.deepu.fast.app.images.ImagePrep
import dev.deepu.fast.app.images.Pictures
import dev.deepu.fast.app.newthread.Shares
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

  val shares: Shares by lazy(LazyThreadSafetyMode.NONE) { Shares(core, ::pictures, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) }

  @Volatile private var network: NetworkMonitor? = null

  private val picturesMade = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    val memoryClass = getSystemService(ActivityManager::class.java)?.memoryClass ?: DEFAULT_MEMORY_CLASS_MB
    Pictures(core, ImagePrep(contentResolver, imageDir(this)), this, (memoryClass * MB / PICTURE_SHARE).coerceAtMost(MAX_PICTURE_BYTES))
  }
  val pictures: Pictures by picturesMade

  override fun onCreate() {
    super.onCreate()
    val core = CoreFactory.create(this)
    this.core = core
    activities = StartedActivities { event ->
      PerfMarks.lifecycle(event)
      core.lifecycle(event)
    }.also(::registerActivityLifecycleCallbacks)
    core.start(firstFrame)
    if (BuildConfig.DEFAULT_CLIENT == "real") {
      CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        network =
          NetworkMonitor.install(
            this@FastApp,
            onEvent = { event ->
              PerfMarks.network(this@FastApp, event)
              core.network(event)
            },
            onMetered = core::metered,
          )
      }
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (!::core.isInitialized) return
    val pressure = memoryPressureFor(level) ?: return
    core.trimMemory(pressure)
    if (picturesMade.isInitialized()) pictures.trim()
  }

  @Deprecated("Deprecated in Java")
  override fun onLowMemory() {
    super.onLowMemory()
    if (!::core.isInitialized) return
    core.trimMemory(MemoryPressure.Low)
    if (picturesMade.isInitialized()) pictures.trim()
  }

  internal companion object {
    private const val MB = 1024 * 1024
    private const val DEFAULT_MEMORY_CLASS_MB = 128
    private const val PICTURE_SHARE = 8
    private const val MAX_PICTURE_BYTES = 48 * MB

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
