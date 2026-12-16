package dev.deepu.fast.app

import android.app.Application
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import org.robolectric.RuntimeEnvironment
import dev.deepu.fast.core.runtime.AppLifecycle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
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
}
