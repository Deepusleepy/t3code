package dev.deepu.fast.app.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.widget.TextView
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.R
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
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

  @Test
  @Config(application = FastApp::class)
  fun disablingCancelsObservationImmediatelyAndRepinningStartsOneNewJob() {
    val context = RuntimeEnvironment.getApplication() as FastApp
    val manager = shadowOf(AppWidgetManager.getInstance(context))
    val provider = ComponentName(context, FastWidgetProvider::class.java)
    manager.bindAppWidgetId(1, provider)
    WidgetSnapshotStore.observeIfPinned(context)
    val first = checkNotNull(context.widgetObserver)
    assertTrue(first.isActive)

    manager.bindAppWidgetId(1, ComponentName(context, "Removed"))
    WidgetSnapshotStore.publish(context, WidgetSnapshotStore.snapshot(7, emptyList(), emptyList(), emptyList(), emptyList()))
    FastWidgetProvider().onDisabled(context)
    assertEquals(0, WidgetSnapshotStore.read(context).length())
    assertTrue(first.isCancelled)
    assertNull(context.widgetObserver)

    manager.bindAppWidgetId(2, provider)
    WidgetSnapshotStore.observeIfPinned(context)
    val restarted = checkNotNull(context.widgetObserver)
    assertNotSame(first, restarted)
    assertTrue(restarted.isActive)
    WidgetSnapshotStore.observeIfPinned(context)
    assertSame(restarted, context.widgetObserver)
  }

  @Test
  @Config(application = FastApp::class)
  fun removingTheLastWidgetStopsObservationAndReinstallingStartsOneNewJob() {
    val app = RuntimeEnvironment.getApplication() as FastApp
    val manager = AppWidgetManager.getInstance(app)
    val provider = ComponentName(app, FastWidgetProvider::class.java)
    val removed = ComponentName(app, "Removed")
    shadowOf(manager).bindAppWidgetId(1, provider)
    shadowOf(manager).bindAppWidgetId(2, provider)
    WidgetSnapshotStore.observeIfPinned(app)
    val first = checkNotNull(app.widgetObserver)
    shadowOf(manager).bindAppWidgetId(1, removed)
    WidgetSnapshotStore.refresh(app, manager, intArrayOf(2))
    assertSame(first, app.widgetObserver)
    assertTrue(first.isActive)
    shadowOf(manager).bindAppWidgetId(2, removed)
    WidgetSnapshotStore.publishIfPinned(app) { error("Built a snapshot after removal") }
    runBlocking { withTimeout(5_000) { first.join() } }
    assertTrue(first.isCancelled)
    assertNull(app.widgetObserver)
    shadowOf(manager).bindAppWidgetId(3, provider)
    WidgetSnapshotStore.refresh(app, manager, intArrayOf(3))
    val restarted = checkNotNull(app.widgetObserver)
    assertNotSame(first, restarted)
    WidgetSnapshotStore.observeIfPinned(app)
    assertSame(restarted, app.widgetObserver)
    assertTrue(restarted.isActive)
    shadowOf(manager).bindAppWidgetId(3, removed)
    WidgetSnapshotStore.refresh(app, manager, intArrayOf())
    assertTrue(restarted.isCancelled)
    assertNull(app.widgetObserver)
  }

  @Test
  fun refreshingOneWidgetUpdatesEveryInstalledCopyEvenWhenTheSnapshotIsUnchanged() {
    val app = RuntimeEnvironment.getApplication()
    val manager = AppWidgetManager.getInstance(app)
    val widgets = shadowOf(manager)
    val provider = ComponentName(app, FastWidgetProvider::class.java)
    fun badge(id: Int) = widgets.getViewFor(id).findViewById<TextView>(R.id.widget_badge).text.toString()
    fun snapshot(count: Int) = WidgetSnapshotStore.snapshot(count, emptyList(), emptyList(), emptyList(), emptyList())
    widgets.bindAppWidgetId(1, provider)
    WidgetSnapshotStore.publishIfPinned(app) { snapshot(3) }
    assertEquals("3", badge(1))
    widgets.bindAppWidgetId(2, provider)
    WidgetSnapshotStore.refresh(app, manager, intArrayOf(1))
    assertEquals("3", badge(2))
    WidgetSnapshotStore.publishIfPinned(app) { snapshot(4) }
    assertEquals("4", badge(1))
    assertEquals("4", badge(2))
  }
}
