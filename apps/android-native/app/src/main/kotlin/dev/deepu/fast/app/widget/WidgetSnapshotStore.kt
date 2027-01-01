package dev.deepu.fast.app.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.compose.runtime.snapshotFlow
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.nav.AppShortcuts
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal object WidgetSnapshotStore {
  const val UPDATED = "updatedAtEpochMs"
  private const val MAX_ID = 256
  private const val MAX_TITLE = 96
  private const val MAX_JSON = 12_288
  private val sensitive by lazy { Regex("""(?i)://|bearer\s|password|secret|token|api[_ -]?key|\bsk-|gh[pousr]_|github_pat_|[a-z0-9_+/=-]{32}""") }

  private fun AppWidgetManager.ids(context: Context) =
    getAppWidgetIds(ComponentName(context, FastWidgetProvider::class.java))

  @Synchronized
  fun observeIfPinned(app: FastApp) {
    if (app.firstFrame.isCompleted) AppShortcuts.start(app)
    app.observeWidgets(AppWidgetManager.getInstance(app).ids(app).isNotEmpty())
  }

  @Synchronized
  fun stopObserving(context: Context) {
    (context.applicationContext as? FastApp)?.observeWidgets(false)
  }

  suspend fun observe(app: FastApp) {
    app.core.startup.first { it is Startup.Ready }
    coroutineScope {
      launch {
        app.firstFrame.await()
        snapshotFlow { app.activities.fronts.intValue }.collect { refreshIfPinned(app, System.currentTimeMillis()) }
      }
      app.core.threads.collect { publishIfPinned(app) { snapshot(app.core.threads.value) } }
    }
  }

  @Synchronized
  internal fun publishIfPinned(context: Context, build: () -> JSONObject) {
    val manager = AppWidgetManager.getInstance(context)
    val ids = manager.ids(context)
    if (ids.isEmpty()) {
      stopObserving(context)
      return
    }
    val summary = build()
    if (publish(context, summary)) manager.updateAppWidget(ids, WidgetRenderer.render(context, summary))
  }

  private fun snapshot(list: ThreadListModel) = snapshot(
    list.badge,
    list.waiting,
    list.section(ThreadListSection.Working),
    list.section(ThreadListSection.Pinned),
    list.section(ThreadListSection.Active),
  )

  internal fun snapshot(
    badge: Int,
    waiting: List<ThreadListRow>,
    working: List<ThreadListRow>,
    pinned: List<ThreadListRow>,
    active: List<ThreadListRow>,
    updatedAtEpochMs: Long = System.currentTimeMillis(),
  ): JSONObject {
    val threads = JSONArray()
    fun append(rows: List<ThreadListRow>, needsYou: Boolean) {
      for (row in rows) {
        if (threads.length() == 3) return
        if (!row.onHost || (!needsYou && row.attention is Attention.Waiting)) continue
        val env = row.ref.environmentId.value
        val id = row.ref.threadId.value
        if (!validId(env) || !validId(id)) continue
        val subtitle = when {
          needsYou -> "Waiting for you"
          row.status == RowStatus.Working -> "Working"
          row.status == RowStatus.Preparing -> "Preparing"
          else -> "Active"
        }
        threads.put(
          JSONObject().put("envId", env).put("threadId", id)
            .put("title", displayTitle(row.title))
            .put("subtitle", subtitle).put("waiting", needsYou)
        )
      }
    }
    append(waiting, true)
    append(working, false)
    append(pinned, false)
    append(active, false)
    return JSONObject().put("needsAttentionCount", badge).put("activeCount", working.size + pinned.size + active.size).put("threads", threads)
      .put(UPDATED, updatedAtEpochMs)
  }

  internal fun displayTitle(raw: String?): String {
    val title = raw.orEmpty().take(MAX_TITLE).trimEnd { it.isHighSurrogate() }
    return if (title.isBlank() || title.any { it.isISOControl() } || sensitive.containsMatchIn(title)) "Untitled thread" else title
  }

  private fun validId(value: String) = value.length in 1..MAX_ID && value.isNotBlank()

  private fun preferences(context: Context) = context.getSharedPreferences("fast_widget", Context.MODE_PRIVATE)

  internal fun publish(context: Context, snapshot: JSONObject): Boolean {
    val previous = read(context)
    val updated = previous.optLong(UPDATED)
    if (updated > 0 && previous.put(UPDATED, snapshot.optLong(UPDATED)).toString() == snapshot.toString()) {
      snapshot.put(UPDATED, updated)
      return false
    }
    preferences(context).edit().putString("snapshot", snapshot.toString()).apply()
    return true
  }

  internal fun read(context: Context): JSONObject = runCatching {
    val json = preferences(context).getString("snapshot", null) ?: return JSONObject()
    require(json.length <= MAX_JSON)
    val snapshot = JSONObject(json)
    require(snapshot.get("needsAttentionCount") as Int >= 0 && snapshot.get("activeCount") as Int >= 0)
    val updated = snapshot.opt(UPDATED)
    require(updated == null || updated is Long || updated is Int)
    val threads = snapshot.getJSONArray("threads")
    require(threads.length() <= 3)
    for (i in 0 until threads.length()) {
      val row = threads.getJSONObject(i)
      require(validId(row.get("envId") as String) && validId(row.get("threadId") as String))
      val title = row.get("title") as String
      require(title.length in 1..MAX_TITLE && !sensitive.containsMatchIn(title))
      require(row.get("waiting") is Boolean)
      when (row.get("subtitle")) {
        "Waiting for you", "Working", "Preparing", "Active" -> Unit
        else -> return JSONObject()
      }
    }
    snapshot
  }.getOrElse { JSONObject() }

  suspend fun refreshIfPinned(context: Context, nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
    synchronized(this@WidgetSnapshotStore) {
      val manager = AppWidgetManager.getInstance(context)
      val ids = manager.ids(context)
      if (ids.isNotEmpty()) manager.updateAppWidget(ids, WidgetRenderer.render(context, read(context), nowMs))
    }
  }

  @Synchronized
  fun refresh(context: Context, manager: AppWidgetManager, ids: IntArray) {
    val installed = manager.ids(context)
    val app = context.applicationContext as? FastApp
    app?.observeWidgets(installed.isNotEmpty())
    if (installed.isEmpty() || ids.isEmpty()) return
    val summary = if (app != null && app.core.startup.value is Startup.Ready) {
      snapshot(app.core.threads.value).also { publish(context, it) }
    } else read(context)
    manager.updateAppWidget(installed, WidgetRenderer.render(context, summary))
  }
}
