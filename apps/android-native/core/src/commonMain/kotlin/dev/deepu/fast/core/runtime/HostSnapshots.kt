package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.admin.AdminPage
import dev.deepu.fast.core.admin.AdminRow
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.issues.IssueCodec
import dev.deepu.fast.core.issues.IssueFilter
import dev.deepu.fast.core.issues.IssueSource
import dev.deepu.fast.core.issues.issuesTransport
import dev.deepu.fast.core.issues.listPayload
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.SnapshotKind
import dev.deepu.fast.core.projects.AdminHost
import dev.deepu.fast.core.pulls.LivePulls
import dev.deepu.fast.core.pulls.PAGE_SIZE
import dev.deepu.fast.core.pulls.PullRequestCodec
import dev.deepu.fast.core.pulls.PullRequestSource
import dev.deepu.fast.core.schedules.HostPage
import dev.deepu.fast.core.schedules.LiveSchedules
import dev.deepu.fast.core.schedules.TaskList
import dev.deepu.fast.core.schedules.taskList
import kotlin.concurrent.Volatile
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal class HostSnapshots(val owner: Owner, val session: SessionPort, prior: HostSnapshots? = null) {
  val admin: MutableStateFlow<Map<AdminPage, AdminRow>> = MutableStateFlow(prior?.admin?.value ?: emptyMap())
  val projects: MutableStateFlow<AdminHost?> = MutableStateFlow(prior?.projects?.value)
  val issues: MutableStateFlow<IssueSource?> = MutableStateFlow(prior?.issues?.value)
  val pulls: MutableStateFlow<PullRequestSource?> = MutableStateFlow(prior?.pulls?.value)
  val schedules: MutableStateFlow<HostPage<TaskList>?> = MutableStateFlow(prior?.schedules?.value)
  @Volatile var issuesAt: TimeMark? = prior?.issuesAt
  @Volatile var pullsAt: TimeMark? = prior?.pullsAt
}

fun T3Core.warmHostSnapshots() = (runtime as Registry).warmSnapshots()

internal fun Registry.hydrateCachedPulls(snapshot: HostSnapshots, scope: CoroutineScope, permits: Semaphore) {
  val owner = snapshot.owner
  val env = owner.env
  scope.launch {
    permits.withPermit {
      if (snapshots(owner) !== snapshot || snapshot.pulls.value != null) return@withPermit
      try {
        val client = LivePulls(this@hydrateCachedPulls)
        val cache = client.cache(owner)
        val saved = cache?.snapshot(owner, SnapshotKind.OpenPulls) ?: return@withPermit
        val page = runCatching { PullRequestCodec.list(env, saved.shared().decodeToString()) }.getOrNull() ?: return@withPermit
        snapshot.pulls.compareAndSet(null, PullRequestSource(env, page, true, client.projects(owner), stale = true))
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
      }
    }
  }
}

internal fun Registry.warm(snapshot: HostSnapshots, scope: CoroutineScope, permits: Semaphore) {
  val owner = snapshot.owner
  val env = owner.env
  fun read(fetch: suspend () -> Unit) {
    scope.launch {
      permits.withPermit {
        if (snapshots(owner) !== snapshot) return@withPermit
        try {
          withTimeoutOrNull(12_000) { fetch() }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          return@withPermit
        }
      }
    }
  }
  read {
    val tools = tools(env)
    try {
      tools.resources()
    } finally {
      tools.close()
    }
  }
  read {
    val client = LivePulls(this)
    val cache = client.cache(owner)
    val saved = cache?.snapshot(owner, SnapshotKind.OpenPulls)
    if (saved != null) {
      val page = runCatching { PullRequestCodec.list(env, saved.shared().decodeToString()) }.getOrNull()
      if (page != null) snapshot.pulls.compareAndSet(null, PullRequestSource(env, page, true, client.projects(owner), stale = true))
    }
    val held = snapshot.pulls.value
    if (held?.stale == false) return@read
    val raw = client.request(owner, "pullRequests.list", """{"state":"open","limit":$PAGE_SIZE}""")
    val page = PullRequestCodec.list(env, raw)
    if (snapshots(owner) !== snapshot) return@read
    if (page.errors.isEmpty() && snapshot.pulls.compareAndSet(held, PullRequestSource(env, page, true, client.projects(owner)))) {
      snapshot.pullsAt = TimeSource.Monotonic.markNow()
      cache?.save(owner, SnapshotKind.OpenPulls, Blob.adopt(raw.encodeToByteArray()))
    } else if (page.errors.any { !it.mayRetain }) {
      snapshot.pulls.compareAndSet(held, null)
      snapshot.pullsAt = null
      cache?.save(owner, SnapshotKind.OpenPulls, null)
    }
  }
  read {
    val client = issuesTransport()
    val raw = client.request(owner, "issues.list", listPayload(IssueFilter(), null, false))
    val page = IssueCodec.list(env, raw)
    if (page.errors.isEmpty() && snapshot.issues.compareAndSet(null, IssueSource(env, page))) {
      snapshot.issuesAt = TimeSource.Monotonic.markNow()
    }
  }
  read {
    val source = LiveSchedules(this, true)
    val host = source.hosts.first().find { it.owner == owner && it.online } ?: return@read
    val raw = source.subscribe(host, "scheduledTasks.subscribe", "{}").first()
    snapshot.schedules.compareAndSet(null, HostPage(host, taskList(raw)))
  }
}
