package dev.deepu.fast.app.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.json.JSONArray
import org.json.JSONObject

internal object WidgetSnapshotStore {
  private const val MAX_ID = 256
  private const val MAX_TITLE = 96
  private const val MAX_JSON = 12_288
  private val sensitive = Regex("""(?i)://|bearer\s|password|secret|token|api[_ -]?key|\bsk-|gh[pousr]_|github_pat_|[a-z0-9_+/=-]{32}""")

  fun observeAfterFirstFrame(app: FastApp) = app.core.threads.onEach { list ->
    val summary = snapshot(
      list.badge,
      list.waiting,
      list.section(ThreadListSection.Working),
      list.section(ThreadListSection.Pinned),
      list.section(ThreadListSection.Active),
    )
    publish(app, summary)
  }.launchIn(CoroutineScope(Dispatchers.IO))

  internal fun snapshot(
    badge: Int,
    waiting: List<ThreadListRow>,
    working: List<ThreadListRow>,
    pinned: List<ThreadListRow>,
    active: List<ThreadListRow>,
  ): JSONObject {
    val threads = JSONArray()
    fun append(rows: List<ThreadListRow>, needsYou: Boolean) {
      for (row in rows) {
        if (threads.length() == 3) return
        if (!row.onHost || (!needsYou && row.attention is Attention.Waiting)) continue
        val env = row.ref.environmentId.value
        val id = row.ref.threadId.value
        if (!validId(env) || !validId(id)) continue
        val title = row.title.orEmpty().take(MAX_TITLE).trimEnd { it.isHighSurrogate() }
        val subtitle = when {
          needsYou -> "Waiting for you"
          row.status == RowStatus.Working -> "Working"
          row.status == RowStatus.Preparing -> "Preparing"
          else -> "Active"
        }
        threads.put(
          JSONObject().put("envId", env).put("threadId", id)
            .put("title", if (title.isBlank() || sensitive.containsMatchIn(title)) "Untitled thread" else title)
            .put("subtitle", subtitle).put("waiting", needsYou)
        )
      }
    }
    append(waiting, true)
    append(working, false)
    append(pinned, false)
    append(active, false)
    return JSONObject().put("needsAttentionCount", badge).put("activeCount", working.size + pinned.size + active.size).put("threads", threads)
  }

  private fun validId(value: String) = value.length in 1..MAX_ID && value.isNotBlank()

  private fun preferences(context: Context) = context.getSharedPreferences("fast_widget", Context.MODE_PRIVATE)

  @Synchronized
  internal fun publish(context: Context, snapshot: JSONObject) {
    val prefs = preferences(context)
    val json = snapshot.toString()
    if (prefs.all["snapshot"] == json) return
    prefs.edit().putString("snapshot", json).apply()
    val manager = AppWidgetManager.getInstance(context)
    val ids = manager.getAppWidgetIds(ComponentName(context, FastWidgetProvider::class.java))
    if (ids.isNotEmpty()) manager.updateAppWidget(ids, WidgetRenderer.render(context, snapshot))
  }

  internal fun read(context: Context): JSONObject = runCatching {
    val json = preferences(context).getString("snapshot", null) ?: return JSONObject()
    require(json.length <= MAX_JSON)
    val snapshot = JSONObject(json)
    require(snapshot.get("needsAttentionCount") as Int >= 0 && snapshot.get("activeCount") as Int >= 0)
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

  @Synchronized
  fun refresh(context: Context, manager: AppWidgetManager, ids: IntArray) {
    manager.updateAppWidget(ids, WidgetRenderer.render(context, read(context)))
  }
}
