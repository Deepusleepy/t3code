package dev.deepu.fast.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.util.TypedValue
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import dev.deepu.fast.app.prefs.AsyncPrefsStore
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.NetworkEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FastAppLifecycleTest {
  private val app: Application = RuntimeEnvironment.getApplication()
  private val edges = ArrayList<AppLifecycle>()
  private val activities = StartedActivities(edges::add).also(app::registerActivityLifecycleCallbacks)

  @After
  fun unregister() = app.unregisterActivityLifecycleCallbacks(activities)

  @Test
  @Config(application = FastApp::class)
  fun launchAndIncomingSharesLeavePictureSetupUntilAfterDraw() {
    val fast = app as FastApp
    val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Shared")
    val screen = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
    try {
      assertEquals(false, fast.firstFrame.isCompleted)
      assertEquals("Shared", fast.shares.unstored.single().text)
      assertEquals(false, fast.picturesInitialized)
      fast.firstFrame.complete(Unit)
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      assertEquals(true, fast.picturesInitialized)
    } finally {
      screen.pause().stop().destroy()
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(ShadowChoreographer.getFrameDelay())
    }
  }

  @Test
  fun preferencesWaitForDrawAndSerializeEditsAfterMalformedInput() = runBlocking {
    val main = Looper.getMainLooper().thread
    val frame = CompletableDeferred<Unit>()
    val job = Job()
    val prefs = app.getSharedPreferences("async", Context.MODE_PRIVATE)
    prefs.edit().putString("count", "damaged").commit()
    val calls = mutableListOf<String>()
    fun record(action: String) {
      check(frame.isCompleted && Thread.currentThread() !== main)
      calls.add(action)
    }
    val context = object : ContextWrapper(app) {
      override fun getApplicationContext() = this
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        record("open")
        return super.getSharedPreferences(name, mode)
      }
    }
    try {
      val store = AsyncPrefsStore(context, CoroutineScope(job), frame, "async", 0, {
        record("read")
        it["count"] as Int
      }) { count ->
        record("write $count")
        putInt("count", count)
      }
      store.update { it + 1 }
      store.update { it + 2 }
      assertEquals(0, store.state.value)
      assertEquals(emptyList<String>(), calls)
      frame.complete(Unit)
      withTimeout(5_000) { store.state.first { it == 3 } }
      assertEquals(listOf("open", "read", "write 1", "write 3"), calls)
      assertEquals(3, prefs.getInt("count", -1))
    } finally {
      job.cancelAndJoin()
    }
  }

  @Test
  fun aRotationOrASecondActivityDoesNotPutTheCoreBehind() {
    val first = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    assertEquals(listOf(AppLifecycle.Foreground), edges)

    val rotated = Configuration(first.get().resources.configuration).apply { orientation = Configuration.ORIENTATION_LANDSCAPE }
    first.configurationChange(rotated)
    assertEquals(listOf(AppLifecycle.Foreground), edges)

    val second = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    first.pause().stop()
    assertEquals(listOf(AppLifecycle.Foreground), edges)
    assertEquals(1, activities.fronts.intValue)

    second.pause().stop()
    assertEquals(listOf(AppLifecycle.Foreground, AppLifecycle.Background), edges)
    second.start()
    assertEquals(listOf(AppLifecycle.Foreground, AppLifecycle.Background, AppLifecycle.Foreground), edges)
    assertEquals(2, activities.fronts.intValue)
  }

  @Test
  @Config(sdk = [34], application = FastApp::class)
  fun aSwitchToDarkModeKeepsTheScreenAndRedrawsItsBarsAndBackground() {
    RuntimeEnvironment.setQualifiers("notnight")
    val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
    val main = Shadows.shadowOf(Looper.getMainLooper())
    main.idleFor(ShadowChoreographer.getFrameDelay())
    fun lightIcons() = screen.get().window.let { WindowCompat.getInsetsController(it, it.decorView).isAppearanceLightStatusBars }
    assertEquals(true, lightIcons())
    val before = screen.get()
    assertEquals(before.getColor(R.color.window_background), (before.window.decorView.background as ColorDrawable).color)
    val dark = Configuration(screen.get().resources.configuration).apply { uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES }
    screen.configurationChange(dark)
    main.idleFor(ShadowChoreographer.getFrameDelay())
    assertSame("the screen is not built again", before, screen.get())
    assertEquals("dark bars need light icons", false, lightIcons())
    val isLight = TypedValue().also { before.theme.resolveAttribute(android.R.attr.isLightTheme, it, true) }.data != 0
    assertEquals("the phone's own dialogs follow", false, isLight)
    assertEquals(before.getColor(R.color.window_background), (before.window.decorView.background as ColorDrawable).color)
    screen.pause().stop().destroy()
  }

  @Test
  @Suppress("DEPRECATION")
  fun trimMemoryLevelsMapToBackgroundAndLowPressure() {
    assertNull(FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
    assertEquals(MemoryPressure.Background, FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
    assertEquals(MemoryPressure.Low, FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
    assertEquals(MemoryPressure.Low, FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
    assertEquals(MemoryPressure.Low, FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    assertEquals(MemoryPressure.Low, FastApp.memoryPressureFor(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
  }

  @Test
  fun networkMonitorReportsOfflineAndAvailableTransitions() {
    val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val events = ArrayList<NetworkEvent>()
    val metered = ArrayList<Boolean>()
    val monitor = NetworkMonitor(cm, events::add, metered::add)
    monitor.start()
    try {
      val shadow = Shadows.shadowOf(cm)
      val callback = shadow.networkCallbacks.single()
      val active = cm.activeNetwork!!
      shadow.setDefaultNetworkActive(false)
      shadow.setActiveNetworkInfo(null)
      callback.onLost(active)
      assertEquals(NetworkEvent.Unavailable, events.last())
      callback.onAvailable(active)
      assertEquals(NetworkEvent.Available, events.last())
      val network = ShadowNetworkCapabilities.newInstance()
      callback.onCapabilitiesChanged(active, network)
      Shadows.shadowOf(network).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
      callback.onCapabilitiesChanged(active, network)
      assertEquals(listOf(true, false), metered)
    } finally {
      monitor.stop()
    }
  }
}
