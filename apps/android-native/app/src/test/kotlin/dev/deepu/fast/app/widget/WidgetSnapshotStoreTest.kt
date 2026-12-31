package dev.deepu.fast.app.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetSnapshotStoreTest {
  @Test
  fun unpinnedUpdatesNeverBuildASnapshotOrOpenPreferences() {
    val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = error("Opened $name")
    }
    val provider = ComponentName(context, FastWidgetProvider::class.java)
    assertTrue(AppWidgetManager.getInstance(context).getAppWidgetIds(provider).isEmpty())
    WidgetSnapshotStore.publishIfPinned(context) { error("Built an unpinned snapshot") }
  }

  @Test
  @Config(application = FastApp::class)
  fun pinningAfterLaunchRefreshesWithoutAnotherThreadUpdate() {
    val app = RuntimeEnvironment.getApplication() as FastApp
    runBlocking { withTimeout(10_000) { app.core.startup.first { it is Startup.Ready } } }
    val manager = AppWidgetManager.getInstance(app)
    val id = 42
    manager.bindAppWidgetIdIfAllowed(id, ComponentName(app, FastWidgetProvider::class.java))
    WidgetSnapshotStore.refresh(app, manager, intArrayOf(id))
    assertEquals(app.core.threads.value.badge, WidgetSnapshotStore.read(app).getInt("needsAttentionCount"))
  }
}
