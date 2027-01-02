package dev.deepu.fast.app

import dev.deepu.fast.core.runtime.connectPackageName
import dev.deepu.fast.core.usage.usageMonitor
import dev.deepu.fast.core.runtime.warmHostSnapshots
import dev.deepu.fast.app.usage.usageRange
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.clearConnectSelections
import dev.deepu.fast.core.runtime.connectSelections
import dev.deepu.fast.core.runtime.removeConnectSelections
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin
import dev.deepu.fast.app.home.HomePrefs
import dev.deepu.fast.app.theme.ChatOption
import android.app.ActivityManager
import android.app.Application
import android.os.Build
import dev.deepu.fast.app.glass.GlassLens
import android.content.ComponentCallbacks2
import dev.deepu.fast.app.cloud.ConnectController
import dev.deepu.fast.app.cloud.connectController
import dev.deepu.fast.app.images.ImagePrep
import dev.deepu.fast.app.images.Pictures
import dev.deepu.fast.app.nav.AppShortcuts
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.notify.AttentionNotifier
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.diagnostics.LocalDiagnostics
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.widget.WidgetSnapshotStore
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.T3Core
import java.util.concurrent.Executor
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FastApp : Application() {
  private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO + reportFailure)
  private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + reportFailure)
  internal val notifications get() = DevicePreferences.get(this).notifications
  internal val speech by lazy { dev.deepu.fast.app.speech.SpeechPrefs(this, io) }
  internal val homePrefs by lazy { HomePrefs() }
  internal val activeThread = MutableStateFlow<ThreadRef?>(null)
  internal val transport by lazy { LazyTransport() }
  private val connectLock = Any()
  @Volatile private var controller: ConnectController? = null
  private var connectWatch: Job? = null
  private val resumedChallengeState = MutableStateFlow(false)
  internal val resumedChallenge: StateFlow<Boolean> = resumedChallengeState.asStateFlow()
  internal val connect: ConnectController
    get() = controller ?: synchronized(connectLock) {
      controller ?: connectController(core, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + reportFailure), transport)
        .also { controller = it }
    }

  internal fun retryConnectStartup() {
    controller?.retryStartup()
  }

  private fun startConnect() {
    val current = connect
    connectWatch?.cancel()
    resumedChallengeState.value = current.resumedChallenge
    connectWatch = main.launch {
      snapshotFlow { current.resumedChallenge }.collect { resumedChallengeState.value = it }
    }
    current.start(core::clearConnectSelections, core::removeConnectSelections, core::connectSelections)
  }

  internal suspend fun resetLocalData() = withContext(NonCancellable) {
    val old = withContext(Dispatchers.Main.immediate) {
      connectWatch?.cancel()
      connectWatch = null
      resumedChallengeState.value = false
      synchronized(connectLock) {
        val held = controller
        controller = null
        held
      }
    }
    old?.close()
    shares.reset()
    core.reset()
    widgetObserver?.cancelAndJoin()
    withContext(Dispatchers.IO) {
      WidgetSnapshotStore.clearSnapshot(this@FastApp)
      WidgetSnapshotStore.observeIfPinned(this@FastApp)
      AppShortcuts.clear(this@FastApp)
    }
    if (BuildConfig.DEFAULT_CLIENT == "real") {
      withContext(Dispatchers.Main.immediate) {
        if (core.startup.value == Startup.Ready) startConnect()
      }
    }
  }

  internal val firstFrame = CompletableDeferred<Unit>()
  lateinit var core: T3Core
    private set

  lateinit var activities: StartedActivities
    private set

  val pairings: Pairings by lazy(LazyThreadSafetyMode.NONE) {
    Pairings(core, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + reportFailure))
  }

  val shares: Shares by lazy(LazyThreadSafetyMode.NONE) {
    val afterFrame = Executor { task -> firstFrame.invokeOnCompletion { mainExecutor.execute(task) } }
    Shares(core, ::pictures, CoroutineScope(SupervisorJob() + afterFrame.asCoroutineDispatcher()))
  }

  internal var widgetObserver: Job? = null
    private set

  internal fun observeWidgets(pinned: Boolean) {
    if (!pinned) {
      widgetObserver?.cancel()
      widgetObserver = null
    } else if (widgetObserver?.isActive != true) {
      widgetObserver = io.launch { WidgetSnapshotStore.observe(this@FastApp) }
    }
  }

  @Volatile private var network: NetworkMonitor? = null

  private val picturesHolder = lazy {
    Pictures(core, this, firstFrame, { ImagePrep(contentResolver, imageDir(this), resize = {
      ChatOption.Resize in DevicePreferences.get(this).appearance.personalization.state.value.chat
    }, conserveData = { NetworkMonitor.conserveData }) }) {
      val memoryClass = getSystemService(ActivityManager::class.java)?.memoryClass ?: DEFAULT_MEMORY_CLASS_MB
      (memoryClass * MB / PICTURE_SHARE).coerceAtMost(MAX_PICTURE_BYTES)
    }
  }
  val pictures: Pictures get() = picturesHolder.value
  internal val picturesInitialized get() = picturesHolder.isInitialized() && picturesHolder.value.initialized

  override fun onCreate() {
    LocalDiagnostics.install(this)
    super.onCreate()
    DevicePreferences.get(this)
    val core = CoreFactory.create(this)
    core.connectPackageName(packageName)
    this.core = core
    activities = StartedActivities { event ->
      PerfMarks.lifecycle(event)
      core.lifecycle(event)
      if (event == dev.deepu.fast.core.runtime.AppLifecycle.Foreground) {
        controller?.retryStartup()
        io.launch {
          firstFrame.await()
          WidgetSnapshotStore.refreshIfPinned(this@FastApp)
        }
      }
    }.also(::registerActivityLifecycleCallbacks)
    core.start(firstFrame)
    if (Build.VERSION.SDK_INT >= 33) io.launch {
      firstFrame.await()
      GlassLens.prewarm()
    }
    io.launch { homePrefs.observe(this@FastApp) }
    io.launch {
      firstFrame.await()
      if (BuildConfig.DEFAULT_CLIENT == "real") {
        network =
          NetworkMonitor.install(
            this@FastApp,
            onEvent = { event ->
              PerfMarks.network(this@FastApp, event)
              core.network(event)
            },
            onMetered = core::metered,
            onSlow = core::slowLink,
          )
      }
      core.usageMonitor(usageRange())
      core.warmHostSnapshots()
      AppShortcuts.start(this@FastApp)
      WidgetSnapshotStore.observeIfPinned(this@FastApp)
      val prefs = notifications.first { it != null } ?: return@launch
      AttentionNotifier(this@FastApp).observe(core, activeThread, prefs.mode)
    }
    if (BuildConfig.DEFAULT_CLIENT == "real") {
      io.launch {
        firstFrame.await()
        core.startup.first { it == Startup.Ready }
        withContext(Dispatchers.Main.immediate) { startConnect() }
      }
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (!::core.isInitialized) return
    val pressure = memoryPressureFor(level) ?: return
    core.trimMemory(pressure)
    if (picturesInitialized) pictures.trim(all = pressure == MemoryPressure.Low)
  }

  @Deprecated("Deprecated in Java")
  override fun onLowMemory() {
    super.onLowMemory()
    if (!::core.isInitialized) return
    core.trimMemory(MemoryPressure.Low)
    if (picturesInitialized) pictures.trim(all = true)
  }

  internal companion object {
    private const val MB = 1024 * 1024
    private const val DEFAULT_MEMORY_CLASS_MB = 128
    private const val PICTURE_SHARE = 8
    private const val MAX_PICTURE_BYTES = 12 * MB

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
