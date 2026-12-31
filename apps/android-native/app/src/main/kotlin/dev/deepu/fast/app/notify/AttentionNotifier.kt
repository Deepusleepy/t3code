package dev.deepu.fast.app.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.WaitingSignal
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

internal class AttentionNotifier(context: Context) {
  private val app = context.applicationContext
  private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
  private val history = app.getSharedPreferences("notification_history", Context.MODE_PRIVATE)

  suspend fun observe(core: T3Core, activeThread: StateFlow<ThreadRef?>, mode: StateFlow<NotificationMode>) {
    observe(
      combine(core.startup, core.threads) { startup, threads -> startup to threads }
        .filter { (startup, _) -> startup == Startup.Ready }
        .map { (_, threads) -> threads.attention },
      activeThread,
      mode,
    )
  }

  internal suspend fun observe(rows: Flow<List<ThreadListRow>>, activeThread: StateFlow<ThreadRef?>, mode: StateFlow<NotificationMode>) {
    NotificationChannels.create(manager)
    val diff = AttentionDiff(history.all.mapValues { it.value as Long })
    combine(rows.distinctUntilChanged(), activeThread, mode) { items, active, preference ->
      diff.update(items, active, preference)
    }.collect { change ->
      if (change != null) {
        if (change.updates.isNotEmpty()) {
          val editor = history.edit()
          change.updates.forEach { (key, version) -> editor.putLong(key, version) }
          editor.apply()
        }
        render(change)
      }
    }
  }

  private fun render(change: Changes) {
    val posted = manager.activeNotifications.filter { it.id == THREAD || it.id == SUMMARY }
    val old = posted.filter { it.id == THREAD }.associate { it.tag to it.notification }
    val summaries = posted.filter { it.id == SUMMARY }.associate { it.tag to it.notification }
    val channels =
      if (change.notices.isEmpty() || !NotificationChannels.allowed(app, manager)) emptySet()
      else manager.notificationChannels.filter { it.importance != NotificationManager.IMPORTANCE_NONE }.mapTo(mutableSetOf()) { it.id }
    val visible = change.notices.filter { notice ->
      notice.channel in channels && (change.isNew(notice) || old[notice.tag]?.extras?.getString(EVENT) == notice.key)
    }
    val groups = visible.groupBy { it.ref.environmentId }
    val remaining = visible.mapTo(mutableSetOf()) { it.tag }
    for (tag in old.keys - remaining) manager.cancel(tag, THREAD)
    val kept = mutableSetOf<String>()
    for ((env, notices) in groups) {
      val group = "host:${env.value}".takeIf { notices.size > 1 }
      val alert = notices.firstOrNull(change::isNew)
      for (notice in notices) {
        val previous = old[notice.tag]
        if (previous?.extras?.getString(EVENT) == notice.key && previous.group == group) continue
        val builder = builder(notice)
          .setContentTitle(notice.title)
          .setContentText(notice.message)
          .setSubText(notice.host)
          .setAutoCancel(true)
          .setGroup(group)
        builder.extras.putString(EVENT, notice.key)
        if (notice != alert) builder.setOnlyAlertOnce(true).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        manager.notify(notice.tag, THREAD, builder.build())
      }
      if (group == null) continue
      kept.add(group)
      val first = notices.first()
      val previous = summaries[group]
      if (previous?.number == notices.size && previous.extras.getString(EVENT) == first.key) continue
      val summary = builder(first)
        .setContentTitle(first.host)
        .setContentText("${notices.size} threads")
        .setNumber(notices.size)
        .setGroup(group)
        .setGroupSummary(true)
        .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      summary.extras.putString(EVENT, first.key)
      manager.notify(group, SUMMARY, summary.build())
    }
    for (tag in summaries.keys - kept) manager.cancel(tag, SUMMARY)
  }

  private fun builder(notice: Notice) =
    Notification.Builder(app, notice.channel)
      .setSmallIcon(android.R.drawable.stat_notify_chat)
      .setVisibility(Notification.VISIBILITY_PRIVATE)
      .setContentIntent(NotificationIntents.open(app, notice.ref))

  private companion object {
    const val THREAD = 0x543301
    const val SUMMARY = 0x543302
    const val EVENT = "notification_event"
  }
}

internal data class Notice(
  val ref: ThreadRef,
  val event: String,
  val host: String,
  val title: String,
  val message: String,
  val version: Long = 0,
  val channel: String = NotificationChannels.ATTENTION,
) {
  val tag = "${ref.environmentId.value.length}:${ref.environmentId.value}${ref.threadId.value}"
  val historyKey = "${tag.length}:$tag$event"
  val key = "$version:$historyKey"
}

internal data class Changes(val notices: List<Notice>, val updates: Map<String, Long>) {
  fun isNew(notice: Notice) = updates[notice.historyKey] == notice.version
}

internal class AttentionDiff(previous: Map<String, Long>) {
  private val seen = previous.toMutableMap()
  private var last: Map<ThreadRef, Notice>? = null

  fun update(rows: List<ThreadListRow>, active: ThreadRef?, mode: NotificationMode): Changes? {
    val updates = mutableMapOf<String, Long>()
    val notices = mutableMapOf<ThreadRef, Notice>()
    fun add(notice: Notice) {
      val new = notice.version > (seen[notice.historyKey] ?: Long.MIN_VALUE)
      if (new) {
        seen[notice.historyKey] = notice.version
        updates[notice.historyKey] = notice.version
      }
      if (mode == NotificationMode.Off || notice.ref == active) return
      if (notice.channel == NotificationChannels.FINISHED && mode != NotificationMode.All) return
      val selected = notices[notice.ref]
      val alreadyShowing = last?.get(notice.ref)?.key == notice.key
      if (new || selected == null || (alreadyShowing && selected.historyKey !in updates)) notices[notice.ref] = notice
    }
    for (row in rows) {
      val title = row.title ?: row.projectTitle
      val host = row.environmentLabel ?: row.ref.environmentId.value
      when (val item = row.attention) {
        is Attention.Waiting -> for (signal in item.signals) {
          add(Notice(signal.owner, signal.key(), host, signal.childTitle ?: title, signal.message()))
        }
        is Attention.Result -> add(
          Notice(
            row.ref, "result", host, title,
            message = if (item.failed) "Run failed" else "Run finished",
            version = item.at.epochMs,
            channel = if (item.failed) NotificationChannels.ATTENTION else NotificationChannels.FINISHED,
          )
        )
        null -> Unit
      }
    }
    if (last == notices && updates.isEmpty()) return null
    last = notices
    return Changes(notices.values.toList(), updates)
  }

  private fun WaitingSignal.key() = when {
    request != null -> "request:${request?.id?.value}"
    guestCount > 0 -> "guest:$guestCount"
    else -> "task:${at.epochMs}:$taskId"
  }

  private fun WaitingSignal.message() = when (request?.kind) {
    RequestKind.UserInput -> "Question waiting"
    RequestKind.Command, RequestKind.FileChange, RequestKind.FileRead, RequestKind.Permission, RequestKind.McpElicitation -> "Approval needed"
    else -> "Needs your attention"
  }
}
