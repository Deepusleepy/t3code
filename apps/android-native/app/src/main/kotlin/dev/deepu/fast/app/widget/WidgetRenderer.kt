package dev.deepu.fast.app.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.R
import dev.deepu.fast.app.notify.NotificationIntents
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

internal object WidgetRenderer {
  const val NEW_TASK = "${LaunchRequest.SCHEME}://new-task"
  private val rows = intArrayOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3)
  private val titles = intArrayOf(R.id.widget_title1, R.id.widget_title2, R.id.widget_title3)
  private val subtitles = intArrayOf(R.id.widget_subtitle1, R.id.widget_subtitle2, R.id.widget_subtitle3)

  internal fun freshness(updated: Long, now: Long): String {
    if (updated <= 0 || updated > now || now - updated > 30 * 60_000L) return "Open to refresh"
    val minutes = (now - updated) / 60_000
    val time = Instant.ofEpochMilli(updated).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
    return if (minutes == 0L) "Updated at $time" else "Updated ${minutes}m ago · $time"
  }

  fun render(context: Context, snapshot: JSONObject, nowMs: Long = System.currentTimeMillis()) = RemoteViews(context.packageName, R.layout.widget_fast).apply {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      setViewOutlinePreferredRadiusDimen(android.R.id.background, android.R.dimen.system_app_widget_background_radius)
    }
    val badge = snapshot.optInt("needsAttentionCount")
    setTextViewText(R.id.widget_badge, if (badge > 99) "99+" else badge.toString())
    setTextViewText(R.id.widget_active, "${snapshot.optInt("activeCount")} active")
    setTextViewText(R.id.widget_freshness, freshness(snapshot.optLong(WidgetSnapshotStore.UPDATED), nowMs))
    val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    setOnClickPendingIntent(R.id.widget_freshness, PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE))
    val newTask = Intent(Intent.ACTION_VIEW, Uri.parse(NEW_TASK), context, MainActivity::class.java)
      .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    setOnClickPendingIntent(R.id.widget_new_task, PendingIntent.getActivity(context, 0, newTask, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    val threads = snapshot.optJSONArray("threads")
    setViewVisibility(R.id.widget_empty, if (threads == null || threads.length() == 0) View.VISIBLE else View.GONE)
    for (i in rows.indices) {
      val row = threads?.optJSONObject(i)
      setViewVisibility(rows[i], if (row == null) View.GONE else View.VISIBLE)
      setTextViewText(titles[i], row?.getString("title"))
      setTextViewText(subtitles[i], row?.getString("subtitle"))
      val dot = if (row?.getBoolean("waiting") == true) R.drawable.widget_waiting else R.drawable.widget_active
      setTextViewCompoundDrawablesRelative(titles[i], dot, 0, 0, 0)
      val target = row?.let { ThreadRef(EnvironmentId(it.getString("envId")), ThreadId(it.getString("threadId"))) }
      setOnClickPendingIntent(rows[i], target?.let { NotificationIntents.open(context, it) })
    }
  }
}
