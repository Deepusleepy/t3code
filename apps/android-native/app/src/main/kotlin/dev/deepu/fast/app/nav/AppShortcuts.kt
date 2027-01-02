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
import dev.deepu.fast.app.reportFailure
import dev.deepu.fast.app.widget.WidgetRenderer
import dev.deepu.fast.app.widget.WidgetSnapshotStore
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.runtime.SessionModel
import dev.deepu.fast.core.runtime.Startup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal class AppShortcuts(private val context: Context) {
  private data class Entry(val ref: ThreadRef?, val title: String)
  private var last: List<Entry>? = null
  private var lastHash = 0
  private var lastHosts: Set<EnvironmentId>? = null

  private fun disableSignedOutPins(manager: ShortcutManager, hosts: Set<EnvironmentId>): Boolean {
    val ids = manager.pinnedShortcuts.map { it.id }.filter { id ->
      if (hosts.isEmpty()) return@filter true
      val thread = DeepLinkParser.parse(id) as? DeepLink.Thread ?: return@filter false
      thread.ref.environmentId !in hosts
    }
    if (ids.isEmpty()) return true
    try {
      val redacted = ids.map { id ->
        ShortcutInfo.Builder(context, id).setShortLabel("Signed out").setLongLabel("Signed out").build()
      }
      return manager.updateShortcuts(redacted)
    } finally {
      manager.disableShortcuts(ids, "Signed out")
    }
  }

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
    val hostsChanged = hosts != lastHosts
    if (!hostsChanged && hash == lastHash && entries == last) return false
    last = null
    lastHosts = null
    try {
      val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
      val pinsUpdated = try {
        !hostsChanged || disableSignedOutPins(manager, hosts)
      } finally {
        if (entries.isEmpty()) manager.removeAllDynamicShortcuts()
      }
      if (entries.isNotEmpty()) {
        val shortcuts = entries.take(manager.maxShortcutCountPerActivity).mapIndexed { rank, entry ->
          val uri = entry.ref?.let(NotificationIntents::uri) ?: Uri.parse(WidgetRenderer.NEW_TASK)
          val intent = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
          ShortcutInfo.Builder(context, uri.toString())
            .setShortLabel(WidgetSnapshotStore.displayTitle(entry.title, 32))
            .setLongLabel(entry.title)
            .setIcon(Icon.createWithResource(context, R.mipmap.terce_launcher))
            .setRank(rank)
            .setIntent(intent)
            .build()
        }
        if (!manager.setDynamicShortcuts(shortcuts)) return false
      }
      if (!pinsUpdated) return false
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      return false
    }
    last = entries
    lastHash = hash
    lastHosts = hosts
    return true
  }

  companion object {
    private var observer: Job? = null
    private val sections = listOf(ThreadListSection.Working, ThreadListSection.Active, ThreadListSection.Pinned, ThreadListSection.Settled)

    fun clear(app: FastApp) {
      AppShortcuts(app).update(emptySet(), emptySequence())
    }

    @Synchronized
    fun start(app: FastApp) {
      if (observer?.isActive == true) return
      observer = CoroutineScope(SupervisorJob() + Dispatchers.IO + reportFailure).launch {
        app.firstFrame.await()
        val shortcuts = AppShortcuts(app)
        val core = app.core
        combine(core.startup, core.environments, core.threads, ::Triple).collect { (startup, environments, list) ->
          if (startup == Startup.Loading) return@collect
          val hosts = environments.filter { startup == Startup.Ready && it.session !is SessionModel.SignedOut }
            .mapTo(mutableSetOf()) { it.id }
          shortcuts.update(hosts, sections.asSequence().flatMap { list.section(it) })
        }
      }
    }
  }
}
