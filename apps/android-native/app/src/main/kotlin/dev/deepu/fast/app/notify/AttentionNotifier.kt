package dev.deepu.fast.app.notify

import dev.deepu.fast.app.R
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.service.notification.StatusBarNotification
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.WaitingSignal
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take

internal class AttentionNotifier(context: Context) {
  private val app = context.applicationContext
  private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
  private val history = app.getSharedPreferences("notification_history", Context.MODE_PRIVATE)

  @OptIn(ExperimentalCoroutinesApi::class)
  suspend fun observe(core: T3Core, activeThread: StateFlow<ThreadRef?>, mode: StateFlow<NotificationMode>) {
    core.startup.first { it == Startup.Ready }
    val loaded = mutableSetOf<EnvironmentId>()
    val hosts = core.environments.flatMapLatest { paired ->
      val waiting = paired.mapNotNull { host ->
        val shell = core.shell(host.id) ?: return@mapNotNull null
        if (shell.value.state?.cursor?.isKnown == true) return@mapNotNull null
        shell.filter { it.state?.cursor?.isKnown == true }
          .take(1)
          .filter { it.state?.threads?.isEmpty == true }
          .map { paired }
      }
      waiting.merge().onStart { emit(paired) }
    }
    val snapshots = combine(core.threads, hosts) { list, paired ->
      val pairedIds = paired.mapTo(mutableSetOf()) { it.id }
      loaded.retainAll(pairedIds)
      for (host in paired) {
        if (host.id in loaded) continue
        val state = core.shell(host.id)?.value?.state ?: continue
        if ((state.cursor.isKnown && state.threads.isEmpty) || list.rows.any { it.onHost && it.ref.environmentId == host.id }) {
          loaded.add(host.id)
        }
      }
      AttentionSnapshot(list.attention, loaded.toSet(), pairedIds) { ref ->
        core.shell(ref.environmentId)?.value?.state?.threads?.get(ref.threadId.value)?.pendingGuestMessageCount == 0
      }
    }
    observe(snapshots, activeThread, mode)
  }

  internal suspend fun observe(snapshots: Flow<AttentionSnapshot>, activeThread: StateFlow<ThreadRef?>, mode: StateFlow<NotificationMode>) {
    NotificationChannels.create(manager)
    val diff = AttentionDiff(history.all)
    var mayHavePosted = true
    val inputs = combine(snapshots, activeThread, mode, ::Triple)
    inputs.distinctUntilChanged { (before, active, mode), (after, nextActive, nextMode) ->
      active == nextActive && mode == nextMode && before.loaded == after.loaded && before.paired == after.paired &&
        before.attention == after.attention && !diff.awaitingGuestClear
    }.collect { (snapshot, active, preference) ->
      val posted by lazy(LazyThreadSafetyMode.NONE) { manager.activeNotifications.filter { it.id == THREAD || it.id == SUMMARY } }
      val change = diff.update(snapshot, active, preference, System.currentTimeMillis()) { tag ->
        posted.firstOrNull { it.id == THREAD && it.tag == tag }?.notification?.extras?.getString(EVENT)
      } ?: return@collect
      if (change.updates.isNotEmpty() || change.removals.isNotEmpty()) {
        val editor = history.edit()
        change.removals.forEach(editor::remove)
        change.updates.forEach { (key, version) -> editor.putLong(key, version) }
        editor.apply()
      }
      if (mayHavePosted || change.notices.isNotEmpty()) mayHavePosted = render(change, posted, active, preference)
    }
  }

  private fun render(change: Changes, posted: List<StatusBarNotification>, active: ThreadRef?, mode: NotificationMode): Boolean {
    val old = posted.filter { it.id == THREAD }.associate { it.tag to it.notification }
    val summaries = posted.filter { it.id == SUMMARY }.associate { it.tag to it.notification }
    val channels =
      if (change.notices.isEmpty() || !NotificationChannels.allowed(app, manager)) emptySet()
      else manager.notificationChannels.filter { it.importance != NotificationManager.IMPORTANCE_NONE }.mapTo(mutableSetOf()) { it.id }
    val visible = change.notices.filter { notice ->
      val postedKey = old[notice.tag]?.extras?.getString(EVENT)
      notice.channel in channels && (change.isNew(notice) || postedKey == notice.key ||
        (postedKey != null && postedKey == change.replacements[notice.ref]))
    }
    val groups = visible.groupBy { it.ref.environmentId }
    val remaining = visible.mapTo(mutableSetOf()) { it.tag }
    val kept = mutableSetOf<String>()
    fun keepSummary(group: String, count: Int, key: String?, title: CharSequence?, create: () -> Notification.Builder) {
      kept.add(group)
      val previous = summaries[group]
      if (previous?.number == count && previous.extras.getString(EVENT) == key) return
      val summary = create()
        .setContentTitle(title)
        .setContentText("$count threads")
        .setNumber(count)
        .setGroup(group)
        .setGroupSummary(true)
        .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      summary.extras.putString(EVENT, key)
      post(group, SUMMARY, summary.build())
    }
    val activeTag = active?.notificationTag()
    for (env in change.awaiting) {
      val prefix = env.tagPrefix()
      val retained = old.filter { (tag, notification) ->
        tag.startsWith(prefix) && tag != activeTag &&
          (mode == NotificationMode.All || notification.channelId == NotificationChannels.ATTENTION)
      }
      remaining.addAll(retained.keys)
      if (retained.size == 1) {
        val (tag, child) = retained.entries.single()
        if (child.group != null) {
          val ungrouped = Notification.Builder.recoverBuilder(app, child).setGroup(null).setOnlyAlertOnce(true)
          post(tag, THREAD, ungrouped.build())
        }
      } else if (retained.size > 1) {
        val group = "host:${env.value}"
        val target = summaries[group]?.contentIntent
        val first = retained.values.firstOrNull { it.contentIntent == target } ?: retained.values.first()
        keepSummary(group, retained.size, first.extras.getString(EVENT), first.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)) {
          builder(first.channelId, first.contentIntent)
        }
      }
    }
    for (tag in old.keys - remaining) manager.cancel(tag, THREAD)
    for ((env, notices) in groups) {
      val group = "host:${env.value}".takeIf { notices.size > 1 }
      val alert = notices.firstOrNull(change::isNew)
      for (notice in notices) {
        val previous = old[notice.tag]
        if (previous?.extras?.getString(EVENT) == notice.key && previous.group == group) continue
        val builder = builder(notice.channel, NotificationIntents.open(app, notice.ref))
          .setContentTitle(notice.title)
          .setContentText(notice.message)
          .setSubText(notice.host)
          .setAutoCancel(true)
          .setGroup(group)
        builder.extras.putString(EVENT, notice.key)
        if (notice != alert) builder.setOnlyAlertOnce(true).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        post(notice.tag, THREAD, builder.build())
      }
      if (group == null) continue
      val first = notices.first()
      keepSummary(group, notices.size, first.key, first.host) { builder(first.channel, NotificationIntents.open(app, first.ref)) }
    }
    for (tag in summaries.keys - kept) manager.cancel(tag, SUMMARY)
    return remaining.isNotEmpty()
  }

  private fun post(tag: String, id: Int, notification: Notification) {
    try {
      manager.notify(tag, id, notification)
    } catch (_: SecurityException) {
      return
    }
  }

  private fun builder(channel: String, intent: PendingIntent) =
    Notification.Builder(app, channel)
      .setSmallIcon(R.drawable.ic_stat_fast)
      .setVisibility(Notification.VISIBILITY_PRIVATE)
      .setContentIntent(intent)

  private companion object {
    const val THREAD = 0x543301
    const val SUMMARY = 0x543302
    const val EVENT = "notification_event"
  }
}

private fun EnvironmentId.tagPrefix() = "${value.length}:$value"

private fun ThreadRef.notificationTag() = environmentId.tagPrefix() + threadId.value

internal class AttentionSnapshot(
  val attention: List<ThreadListRow>,
  val loaded: Set<EnvironmentId>,
  val paired: Set<EnvironmentId>,
  val guestCleared: (ThreadRef) -> Boolean,
)

internal data class Notice(
  val ref: ThreadRef,
  val event: String,
  val host: String,
  val title: String,
  val message: String,
  val resultAt: Long? = null,
  val channel: String = NotificationChannels.ATTENTION,
  val blocking: Boolean = false,
) {
  val tag = ref.notificationTag()
  val historyKey = "${tag.length}:$tag$event"
  val key = "${resultAt ?: 0}:$historyKey"
}

internal class Changes(
  val notices: List<Notice>,
  val updates: Map<String, Long>,
  val removals: Set<String>,
  val replacements: Map<ThreadRef, String>,
  val awaiting: Set<EnvironmentId>,
  private val fresh: Set<String>,
) {
  fun isNew(notice: Notice) = notice.key in fresh
}

internal class AttentionDiff(previous: Map<String, *>) {
  private val seen = mutableMapOf<String, Long>()
  private val discarded = mutableSetOf<String>()
  private val liveOnly = mutableMapOf<String, Long>()
  private val guests = mutableMapOf<ThreadRef, String>()
  private val initialized = mutableSetOf<EnvironmentId>()
  private var last: Map<ThreadRef, Notice>? = null
  private var hadAwaiting = false

  var awaitingGuestClear = false
    private set

  init {
    for ((key, value) in previous) {
      if (value is Long) seen[key] = value else discarded.add(key)
    }
  }

  fun update(snapshot: AttentionSnapshot, active: ThreadRef?, mode: NotificationMode, now: Long, postedKey: (String) -> String?): Changes? {
    val updates = mutableMapOf<String, Long>()
    val removals = discarded.toMutableSet()
    discarded.clear()
    val current = mutableSetOf<String>()
    val fresh = mutableSetOf<String>()
    val notices = mutableMapOf<ThreadRef, Notice>()
    fun add(notice: Notice, at: Long) {
      val key = notice.historyKey
      current.add(key)
      val saved = seen[key] ?: liveOnly[key]
      val newGuest = notice.event == "guest" && guests.put(notice.ref, key) == null
      if (newGuest || saved == null || (notice.resultAt != null && notice.resultAt > saved)) {
        updates[key] = at
        if (notice.ref.environmentId in initialized) fresh.add(notice.key)
      } else if (key !in seen) {
        updates[key] = saved
      }
      if (mode == NotificationMode.Off || notice.ref == active) return
      if (notice.channel == NotificationChannels.FINISHED && mode != NotificationMode.All) return
      val selected = notices[notice.ref]
      val preferred = when {
        selected == null -> true
        notice.blocking != selected.blocking -> notice.blocking
        selected.key in fresh -> false
        notice.key in fresh -> true
        notice.ref.environmentId !in initialized -> postedKey(notice.tag) == notice.key
        else -> last?.get(notice.ref)?.key == notice.key
      }
      if (preferred) notices[notice.ref] = notice
    }
    for (row in snapshot.attention) {
      if (row.ref.environmentId !in snapshot.paired) continue
      val title = row.title ?: row.projectTitle
      val host = row.environmentLabel ?: row.ref.environmentId.value
      when (val item = row.attention) {
        is Attention.Waiting -> for (signal in item.signals) {
          val notice = Notice(signal.owner, signal.key(), host, signal.childTitle ?: title, signal.message(), blocking = signal.blocking)
          add(notice, if (signal.at.isPresent) signal.at.epochMs else now)
        }
        is Attention.Result -> add(
          Notice(
            row.ref, "result", host, title,
            message = if (item.failed) "Run failed" else "Run finished",
            resultAt = item.at.epochMs,
            channel = if (item.failed) NotificationChannels.ATTENTION else NotificationChannels.FINISHED,
          ),
          item.at.epochMs,
        )
        null -> Unit
      }
    }
    initialized.addAll(snapshot.loaded)
    for (row in snapshot.attention) initialized.add(row.ref.environmentId)
    initialized.retainAll(snapshot.paired)
    awaitingGuestClear = false
    for ((ref, key) in guests) {
      if (key in current) continue
      if (snapshot.guestCleared(ref)) removals.add(key) else awaitingGuestClear = true
    }
    reconcileHistory(current, updates, removals)
    val awaiting = if (mode == NotificationMode.Off) emptySet() else snapshot.paired - initialized
    val reconcile = hadAwaiting || awaiting.isNotEmpty()
    hadAwaiting = awaiting.isNotEmpty()
    if (!reconcile && last == notices && updates.isEmpty() && removals.isEmpty() && fresh.isEmpty()) return null
    val replacements = mutableMapOf<ThreadRef, String>()
    for ((ref, notice) in notices) {
      val prior = last?.get(ref) ?: continue
      if (prior.resultAt == null && notice.resultAt == null && prior.key != notice.key) replacements[ref] = prior.key
    }
    last = notices
    return Changes(notices.values.toList(), updates, removals, replacements, awaiting, fresh)
  }

  private fun reconcileHistory(current: Set<String>, updates: MutableMap<String, Long>, removals: MutableSet<String>) {
    liveOnly.clear()
    seen.keys.removeAll(removals)
    val excess = seen.size + updates.keys.count { it !in seen } - MAX_HISTORY
    if (excess > 0) {
      seen.entries.asSequence().filter { it.key !in current }.sortedBy { it.value }
        .take(excess).mapTo(removals) { it.key }
      seen.keys.removeAll(removals)
      if (seen.size > MAX_HISTORY) {
        for (key in seen.keys.drop(MAX_HISTORY)) {
          liveOnly[key] = seen.getValue(key)
          seen.remove(key)
          removals.add(key)
        }
      }
    }
    updates.entries.removeAll { (key, version) ->
      if (key in seen || seen.size < MAX_HISTORY) {
        seen[key] = version
        false
      } else {
        liveOnly[key] = version
        true
      }
    }
    guests.values.removeAll { it !in seen && it !in liveOnly }
  }

  private fun WaitingSignal.key() = when {
    request != null -> "request:${request?.id?.value}"
    guestCount > 0 -> "guest"
    else -> "task:${at.epochMs}:$taskId"
  }

  private fun WaitingSignal.message() = when (request?.kind) {
    RequestKind.UserInput -> "Question waiting"
    RequestKind.Command, RequestKind.FileChange, RequestKind.FileRead, RequestKind.Permission, RequestKind.McpElicitation -> "Approval needed"
    else -> "Needs your attention"
  }

  private companion object {
    const val MAX_HISTORY = 512
  }
}
