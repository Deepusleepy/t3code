package dev.deepu.fast.app.nav

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.R
import dev.deepu.fast.app.notify.NotificationIntents
import dev.deepu.fast.app.widget.WidgetRenderer
import dev.deepu.fast.app.widget.WidgetSnapshotStore
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.SessionModel
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal class AppShortcuts(private val context: Context) {
  private data class Entry(val ref: ThreadRef?, val title: String)
  private var last: List<Entry>? = null
  private var lastHash = 0

  internal fun update(hosts: Set<EnvironmentId>, rows: Sequence<ThreadListRow>): Boolean {
    val entries = buildList<Entry> {
      if (hosts.isEmpty()) return@buildList
      add(Entry(null, "New Chat"))
      for (row in rows) {
        val ref = row.ref
        if (!row.onHost || ref.environmentId !in hosts || any { it.ref == ref }) continue
        if (!DeepLinkParser.validId(ref.environmentId.value) || !DeepLinkParser.validId(ref.threadId.value)) continue
        add(Entry(ref, WidgetSnapshotStore.displayTitle(row.title)))
        if (size == 4) break
      }
    }
    val hash = entries.hashCode()
    if (hash == lastHash && entries == last) return false
    val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
    try {
      if (entries.isEmpty()) {
        manager.removeAllDynamicShortcuts()
      } else {
        val shortcuts = entries.take(manager.maxShortcutCountPerActivity).mapIndexed { rank, entry ->
          val uri = entry.ref?.let(NotificationIntents::uri) ?: Uri.parse(WidgetRenderer.NEW_TASK)
          val intent = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
          ShortcutInfo.Builder(context, uri.toString())
            .setShortLabel(entry.title.take(32).trimEnd { it.isHighSurrogate() })
            .setLongLabel(entry.title)
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setRank(rank)
            .setIntent(intent)
            .build()
        }
        if (!manager.setDynamicShortcuts(shortcuts)) return false
      }
    } catch (_: IllegalStateException) {
      return false
    } catch (_: SecurityException) {
      return false
    }
    last = entries
    lastHash = hash
    return true
  }

  companion object {
    private var observer: Job? = null
    private val sections = listOf(ThreadListSection.Working, ThreadListSection.Active, ThreadListSection.Pinned, ThreadListSection.Settled)

    @Synchronized
    fun start(app: FastApp) {
      if (observer?.isActive == true) return
      observer = CoroutineScope(Dispatchers.IO).launch {
        app.firstFrame.await()
        val shortcuts = AppShortcuts(app)
        val core = app.core
        combine(core.startup, core.environments, core.threads, ::Triple).collect { (startup, environments, list) ->
          val hosts = environments.filter { startup == Startup.Ready && it.session !is SessionModel.SignedOut }
            .mapTo(mutableSetOf()) { it.id }
          shortcuts.update(hosts, sections.asSequence().flatMap { list.section(it) })
        }
      }
    }
  }
}
