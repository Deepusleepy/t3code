package dev.deepu.fast.app.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ShortcutManager
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.R
import dev.deepu.fast.app.nav.AppShortcuts
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.WaitingSignal
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FastWidgetTest {
  private val app get() = RuntimeEnvironment.getApplication()
  private val prefs get() = app.getSharedPreferences("fast_widget", Context.MODE_PRIVATE)
  private val first = row("host/a", "same?name", "Review release").let {
    it.copy(attention = Attention.Waiting(listOf(WaitingSignal(it.ref, null, Timestamp(1), childTitle = "private child"))))
  }
  private val second = row("host b", "same?name", "Run checks").copy(status = RowStatus.Working, section = ThreadListSection.Working)
  private val third = row("host b", "branch/#3", "Update docs")
  private val full get() = WidgetSnapshotStore.snapshot(1, listOf(first), listOf(second), emptyList(), listOf(first, third, row("other", "4", "Fourth")))

  @Test fun launcherLimitsAndDeduplicatesEscapedTargetsAndClearsOnLogout() {
    val manager = checkNotNull(app.getSystemService(ShortcutManager::class.java))
    shadowOf(manager).setMaxShortcutCountPerActivity(5)
    val publisher = AppShortcuts(app)
    val hosts = setOf(first.ref.environmentId, second.ref.environmentId)
    val rows = sequenceOf(first.copy(onHost = false), first, first, second, third.copy(title = "secret key"), row("host b", "four", "Fourth"))
    assertTrue(publisher.update(hosts, rows))
    val entries = manager.dynamicShortcuts.sortedBy { it.rank }
    assertEquals(listOf("New Chat", "Review release", "Run checks", "Untitled thread"), entries.map { it.shortLabel })
    assertTrue(LaunchRequest.from(entries.first().intent, 1).newChat)
    assertEquals(listOf(first.ref, second.ref, third.ref), entries.drop(1).map { LaunchRequest.from(it.intent, 1).thread })
    assertFalse(publisher.update(hosts, rows))
    assertTrue(publisher.update(setOf(first.ref.environmentId), rows))
    assertEquals(2, manager.dynamicShortcuts.size)
    assertTrue(publisher.update(emptySet(), rows))
    assertTrue(manager.dynamicShortcuts.isEmpty())
    assertFalse(publisher.update(emptySet(), rows))
  }

  @Test fun logoutRedactsAndDisablesEveryPinnedShortcut() {
    val manager = checkNotNull(app.getSystemService(ShortcutManager::class.java))
    shadowOf(manager).setMaxShortcutCountPerActivity(5)
    val publisher = AppShortcuts(app)
    val hosts = setOf(first.ref.environmentId, second.ref.environmentId)
    assertTrue(publisher.update(hosts, sequenceOf(first, second)))
    val pins = manager.dynamicShortcuts.sortedBy { it.rank }
    assertEquals(3, pins.size)
    for (pin in pins) assertTrue(manager.requestPinShortcut(pin, null))
    assertTrue(publisher.update(hosts, sequenceOf(first)))
    assertTrue(publisher.update(setOf(first.ref.environmentId), sequenceOf(first)))
    val labels = manager.pinnedShortcuts.associate { it.id to it.shortLabel }
    assertEquals("Review release", labels[pins[1].id])
    assertEquals("Signed out", labels[pins[2].id])
    assertThrows(IllegalArgumentException::class.java) { manager.requestPinShortcut(pins[2], null) }
    assertTrue(publisher.update(emptySet(), emptySequence()))
    assertTrue(manager.dynamicShortcuts.isEmpty())
    assertEquals(pins.map { it.id }.toSet(), manager.pinnedShortcuts.map { it.id }.toSet())
    for (pin in manager.pinnedShortcuts) {
      assertEquals("Signed out", pin.shortLabel)
      assertEquals("Signed out", pin.longLabel)
      assertThrows(IllegalArgumentException::class.java) { manager.requestPinShortcut(pin, null) }
    }
  }

  @Test fun launcherRecoversFromServiceFailureAndNeverPublishesInvisibleTitles() {
    var fail = true
    val context = object : ContextWrapper(app) {
      override fun getSystemService(name: String): Any? {
        if (fail && name == Context.SHORTCUT_SERVICE) throw RuntimeException("Service unavailable")
        return super.getSystemService(name)
      }
    }
    val manager = checkNotNull(app.getSystemService(ShortcutManager::class.java))
    shadowOf(manager).setMaxShortcutCountPerActivity(5)
    val publisher = AppShortcuts(context)
    val hosts = setOf(first.ref.environmentId, second.ref.environmentId)
    val rows = sequenceOf(first.copy(title = "a\u202Eb"), second.copy(title = "\uD83D"), third.copy(title = " ".repeat(31) + "🚀"))
    assertFalse(publisher.update(hosts, rows))
    fail = false
    assertTrue(publisher.update(hosts, rows))
    val entries = manager.dynamicShortcuts.sortedBy { it.rank }.drop(1)
    assertEquals(List(3) { "Untitled thread" }, entries.map { it.shortLabel })
    assertEquals("Untitled thread", WidgetSnapshotStore.displayTitle("a\u200Bb"))
    assertEquals("Untitled thread", WidgetSnapshotStore.displayTitle("a\uDB40\uDC61b"))
    assertEquals("Untitled thread", WidgetSnapshotStore.displayTitle("\uD83D".repeat(96) + "hidden"))
    assertEquals("Launch 🚀", WidgetSnapshotStore.displayTitle("Launch 🚀"))
  }

  @Test fun unchangedDataKeepsItsOriginalAgeAcrossForegroundAndProviderRefreshes() {
    val manager = AppWidgetManager.getInstance(app)
    val widgets = shadowOf(manager)
    widgets.bindAppWidgetId(1, ComponentName(app, FastWidgetProvider::class.java))
    val start = LocalDateTime.of(2024, 1, 1, 7, 15).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    assertTrue(WidgetSnapshotStore.publish(app, full.put("updatedAtEpochMs", start)))
    val original = prefs.getString("snapshot", null)
    assertFalse(WidgetSnapshotStore.publish(app, full.put("updatedAtEpochMs", start + 120_000)))
    assertEquals(original, prefs.getString("snapshot", null))
    runBlocking { WidgetSnapshotStore.refreshIfPinned(app) }
    assertEquals("Updated Jan 1 · 07:15", widgets.getViewFor(1).label(R.id.widget_freshness))
    WidgetSnapshotStore.refresh(app, manager, intArrayOf(1))
    assertEquals(original, prefs.getString("snapshot", null))
    assertEquals("Updated Jan 1 · 07:15", widgets.getViewFor(1).label(R.id.widget_freshness))
    assertEquals("Open to refresh", WidgetRenderer.freshness(-1))
    assertEquals("Open to refresh", WidgetRenderer.freshness(0))
    assertEquals("Open to refresh", inflate(JSONObject()).label(R.id.widget_freshness))
    assertTrue(WidgetSnapshotStore.publish(app, full.put("activeCount", 5).put("updatedAtEpochMs", start + 2_000_000)))
    assertEquals(start + 2_000_000, WidgetSnapshotStore.read(app).getLong("updatedAtEpochMs"))
  }

  @Test
  fun roundTripKeepsOnlyTheFirstThreeDistinctTargetsAndDisplayFields() {
    WidgetSnapshotStore.publish(app, full)
    val stored = prefs.getString("snapshot", null)!!
    assertEquals(setOf("snapshot"), prefs.all.keys)
    assertFalse(stored.contains("private"))
    assertFalse(stored.contains("Fourth"))
    val snapshot = WidgetSnapshotStore.read(app)
    assertEquals(setOf("needsAttentionCount", "activeCount", "threads", "updatedAtEpochMs"), snapshot.keys().asSequence().toSet())
    assertEquals(1, snapshot.getInt("needsAttentionCount"))
    assertEquals(4, snapshot.getInt("activeCount"))
    val threads = snapshot.getJSONArray("threads")
    assertEquals(3, threads.length())
    for ((i, original) in listOf(first, second, third).withIndex()) {
      val item = threads.getJSONObject(i)
      assertEquals(setOf("envId", "threadId", "title", "subtitle", "waiting"), item.keys().asSequence().toSet())
      assertEquals(original.ref.environmentId.value, item.getString("envId"))
      assertEquals(original.ref.threadId.value, item.getString("threadId"))
      assertEquals(original.title, item.getString("title"))
      assertEquals(i == 0, item.getBoolean("waiting"))
    }
  }

  @Test
  fun credentialLikeTitlesAreHiddenAndLongIdsAreNeverTruncatedIntoAnotherTarget() {
    val rows = listOf(
      first.copy(ref = ThreadRef(EnvironmentId("a"), ThreadId("x".repeat(300)))),
      first.copy(title = "Check https://example.org/?token=private"),
      third.copy(title = "sk-private"),
      third.copy(ref = second.ref, title = "x ".repeat(5_000)),
    )
    WidgetSnapshotStore.publish(app, WidgetSnapshotStore.snapshot(0, emptyList(), emptyList(), emptyList(), rows.map { it.copy(attention = null) }))
    val stored = prefs.getString("snapshot", null)!!
    assertFalse(stored.contains("private"))
    val threads = WidgetSnapshotStore.read(app).getJSONArray("threads")
    assertEquals(3, threads.length())
    assertEquals("Untitled thread", threads.getJSONObject(0).getString("title"))
    assertEquals("Untitled thread", threads.getJSONObject(1).getString("title"))
    assertEquals(96, threads.getJSONObject(2).getString("title").length)
  }

  @Test
  fun missingAndDamagedPreferencesFallBackToEmptyAndRecoverOnPublish() {
    assertEquals(0, WidgetSnapshotStore.read(app).length())
    val missingId = full.apply { getJSONArray("threads").getJSONObject(2).remove("envId") }
    val tooMany = full.apply { getJSONArray("threads").put(getJSONArray("threads").get(0)) }
    val leaked = full.apply { getJSONArray("threads").getJSONObject(0).put("subtitle", "private preview") }
    val wrongType = full.apply { getJSONArray("threads").getJSONObject(0).put("envId", JSONObject.NULL) }
    val damaged = listOf(missingId, tooMany, leaked, wrongType, full.put("activeCount", -1)).map { it.toString() }
    for (bad in damaged + listOf("{", "{}", " ".repeat(13_000) + full)) {
      prefs.edit().putString("snapshot", bad).commit()
      assertEquals(0, WidgetSnapshotStore.read(app).length())
    }
    prefs.edit().putInt("snapshot", 12).commit()
    assertEquals(0, WidgetSnapshotStore.read(app).length())
    WidgetSnapshotStore.publish(app, full)
    assertEquals(3, WidgetSnapshotStore.read(app).getJSONArray("threads").length())
  }

  @Test
  @Config(sdk = [30, 34])
  fun eachTapLaunchesTheExactActivityAndEscapedThreadOrNewTask() {
    val view = inflate(full)
    val targets = listOf(
      R.id.widget_row1 to "deepufast://threads/host%2Fa/same%3Fname",
      R.id.widget_row2 to "deepufast://threads/host%20b/same%3Fname",
      R.id.widget_row3 to "deepufast://threads/host%20b/branch%2F%233",
      R.id.widget_new_task to "deepufast://new-task",
    )
    for ((i, target) in targets.withIndex()) {
      assertTrue(view.findViewById<View>(target.first).performClick())
      val intent = shadowOf(app).nextStartedActivity
      assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
      assertEquals(Intent.ACTION_VIEW, intent.action)
      assertEquals(target.second, intent.dataString)
      assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
      assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
      assertNull(intent.extras)
      if (i < 3) assertEquals(listOf(first, second, third)[i].ref, LaunchRequest.from(intent, 1).thread)
    }
  }

  @Test
  fun reapplyingActiveThenEmptyClearsWaitingRowsAndStaleClicks() {
    val view = inflate(full)
    assertEquals("1", view.label(R.id.widget_badge))
    assertEquals("4 active", view.label(R.id.widget_active))
    assertEquals("Review release", view.label(R.id.widget_title1))
    assertEquals("Waiting for you", view.label(R.id.widget_subtitle1))
    assertEquals("Working", view.label(R.id.widget_subtitle2))
    assertEquals("Update docs", view.label(R.id.widget_title3))
    assertEquals(View.GONE, view.findViewById<View>(R.id.widget_empty).visibility)
    val active = WidgetSnapshotStore.snapshot(0, emptyList(), listOf(second), emptyList(), emptyList())
    WidgetRenderer.render(app, active).reapply(app, view)
    assertEquals("0", view.label(R.id.widget_badge))
    assertEquals("1 active", view.label(R.id.widget_active))
    assertEquals("Run checks", view.label(R.id.widget_title1))
    assertEquals("Working", view.label(R.id.widget_subtitle1))
    assertEquals(View.GONE, view.findViewById<View>(R.id.widget_row2).visibility)
    WidgetRenderer.render(app, JSONObject()).reapply(app, view)
    assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_empty).visibility)
    assertEquals("", view.label(R.id.widget_title1))
    for (id in listOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3)) {
      val row = view.findViewById<View>(id)
      assertEquals(View.GONE, row.visibility)
      assertFalse(row.performClick())
    }
  }

  private fun inflate(snapshot: JSONObject) = WidgetRenderer.render(app, snapshot).apply(app, FrameLayout(app))

  private fun View.label(id: Int) = findViewById<TextView>(id).text.toString()

  private fun row(env: String, id: String, title: String) = ThreadListRow(
    ref = ThreadRef(EnvironmentId(env), ThreadId(id)),
    section = ThreadListSection.Active,
    sortKey = "",
    title = title,
    projectId = ProjectId("private project"),
    projectTitle = "private project",
    environmentLabel = "private environment",
    providerInstanceId = "private provider",
    providerLabel = "private label",
    status = RowStatus.Idle,
    statusSinceEpochMs = null,
    updatedAtEpochMs = 1,
    settledAtEpochMs = null,
    snoozedUntilEpochMs = null,
    pinned = false,
    unread = false,
    errorText = "private token",
    groupName = "private group",
    previewText = "private message body",
  )
}
