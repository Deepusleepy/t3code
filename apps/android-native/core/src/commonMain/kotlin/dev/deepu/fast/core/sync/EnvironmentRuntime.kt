package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.CredentialStore
import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.RequestAuthorizer
import dev.deepu.fast.core.commands.Outbox
import dev.deepu.fast.core.feed.FeedDeriver
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.StoredThreadCursor
import dev.deepu.fast.core.store.ThreadStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

class HttpFailure(val code: Int, val body: String) : RuntimeException("HTTP $code")

class NotConnected : RuntimeException("no live connection")

/** Everything one connected environment owns: its socket, list sync, outbox, open/warm threads, and idle prefetcher. */
class EnvironmentRuntime(
  val environmentId: EnvironmentId,
  label: String,
  origin: String,
  capabilities: JsonObject,
  val scope: CoroutineScope,
  val db: Database,
  val threadStore: ThreadStore,
  val deriver: FeedDeriver,
  private val http: HttpTransport,
  sockets: WireSocketFactory,
  private val credentials: CredentialStore,
  private val authorizer: RequestAuthorizer,
  val monotonicMs: () -> Long,
  val wallClockMs: () -> Long,
  val backoff: Backoff = Backoff(),
  liveness: Liveness = Liveness(),
  val reportError: (String, Throwable) -> Unit = { _, _ -> },
  private val idlePrefetchDelayMs: Long = 150L,
  private val idlePrefetchLimit: Int = 3,
  private val maxWarmThreads: Int = 4,
) {
  @Volatile var label: String = label
    private set
  @Volatile var origin: String = origin
    private set
  @Volatile var capabilities: JsonObject = capabilities
    private set
  @Volatile private var foreground = true

  private val threadCursors = ConcurrentHashMap<ThreadId, StoredThreadCursor>()
  val liveLookup = ConcurrentHashMap<String, ThreadSync>()
  val threads = HashMap<String, ThreadSync>()
  private val warmLru = LinkedHashSet<String>()
  private var idlePrefetchJob: Job? = null
  private val idlePrefetchedAt = HashMap<String, Long>()

  val link =
    EnvironmentLink(
      scope = scope,
      sockets = sockets,
      credential = { credentials.load(environmentId) },
      authorizer = authorizer,
      nowMs = monotonicMs,
      liveness = liveness,
      backoff = backoff,
      ackWindow = ::negotiatedAckWindow,
    )
  val shell =
    ShellSync(
      environmentId = environmentId,
      environmentLabel = { this.label },
      supports = ::supports,
      db = db,
      scope = scope,
      link = link,
      backoff = backoff,
      nowMs = wallClockMs,
      monotonicMs = monotonicMs,
      reportError = reportError,
      onThreadRemoved = ::onThreadRemovedFromShell,
      onShellLive = ::scheduleIdlePrefetch,
    )
  val outbox = Outbox(environmentId, db, scope, link.session, wallClockMs, reportError)

  fun startLink() {
    link.start()
  }

  fun startSync() {
    shell.start()
    outbox.start()
  }

  fun start() {
    link.start()
    shell.start()
    outbox.start()
  }

  fun setForeground(active: Boolean) {
    foreground = active
    if (!active) cancelIdlePrefetch()
  }

  fun seedCursors(cursors: Map<ThreadRef, StoredThreadCursor>) {
    for ((ref, cursor) in cursors) {
      if (ref.environmentId == environmentId) threadCursors[ref.threadId] = cursor
    }
  }

  fun cursorFor(threadId: ThreadId): StoredThreadCursor? = threadCursors[threadId]

  fun recordThreadCursor(threadId: ThreadId, cursor: StoredThreadCursor) {
    threadCursors[threadId] = cursor
  }

  fun clearThreadCursor(threadId: ThreadId) {
    threadCursors.remove(threadId)
  }

  fun registerThread(threadId: String, sync: ThreadSync) {
    threads[threadId] = sync
    liveLookup[threadId] = sync
    warmLru.remove(threadId)
  }

  fun markWarm(threadId: String) {
    warmLru.remove(threadId)
    warmLru.add(threadId)
  }

  fun evictExcessWarm(): List<ThreadSync> {
    val evicted = ArrayList<ThreadSync>()
    val iter = warmLru.iterator()
    while (warmLru.size > maxWarmThreads && iter.hasNext()) {
      val id = iter.next()
      val sync = threads[id]
      if (sync != null && sync.viewers == 0) {
        iter.remove()
        threads.remove(id)
        liveLookup.remove(id, sync)
        evicted.add(sync)
      }
    }
    return evicted
  }

  fun removeThread(threadId: String, sync: ThreadSync): Boolean {
    if (threads[threadId] !== sync) return false
    threads.remove(threadId)
    liveLookup.remove(threadId, sync)
    warmLru.remove(threadId)
    return true
  }

  fun takeAllUnviewedThreads(): List<ThreadSync> {
    val unviewed = ArrayList<ThreadSync>()
    val ids = threads.keys.toList()
    for (id in ids) {
      val sync = threads[id] ?: continue
      if (sync.viewers == 0) {
        threads.remove(id)
        liveLookup.remove(id, sync)
        warmLru.remove(id)
        unviewed.add(sync)
      }
    }
    return unviewed
  }

  private fun onThreadRemovedFromShell(threadId: String) {
    val tid = ThreadId(threadId)
    threadCursors.remove(tid)
    val existing = threads[threadId]
    if (existing != null && existing.viewers == 0) {
      removeThread(threadId, existing)
      scope.launch(db.writer) { existing.stop() }
    }
    scope.launch(db.writer) {
      runCatching { db.writeBlocking { threadStore.deleteThread(this, ThreadRef(environmentId, tid)) } }
    }
  }

  fun cancelIdlePrefetch() {
    idlePrefetchJob?.cancel()
    idlePrefetchJob = null
  }

  private fun scheduleIdlePrefetch() {
    if (idlePrefetchLimit <= 0 || !foreground) return
    if (idlePrefetchJob?.isActive == true) return
    idlePrefetchJob =
      scope.launch(db.writer) {
        if (idlePrefetchDelayMs > 0) delay(idlePrefetchDelayMs)
        if (!foreground || shell.sync.value != SyncState.Live) return@launch
        val candidates = pickIdlePrefetchCandidates()
        for (row in candidates) {
          if (!foreground || shell.sync.value != SyncState.Live) return@launch
          if (threads.values.any { it.viewers > 0 && it.isSyncing }) return@launch
          val id = row.ref.threadId.value
          if (id in threads) continue
          val cached = threadCursors[row.ref.threadId]
          if (cached != null && cached.canResume && cached.updatedAtMs >= row.updatedAtEpochMs) continue
          val lastWarmedAt = idlePrefetchedAt[id]
          if (lastWarmedAt != null && lastWarmedAt >= row.updatedAtEpochMs) continue
          idlePrefetchedAt[id] = row.updatedAtEpochMs
          val sync = ThreadSync(row.ref, this@EnvironmentRuntime, cached)
          registerThread(id, sync)
          markWarm(id)
          val tail = runCatching { threadStore.readTail(row.ref, 60) }.getOrNull()
          sync.start(tail)
          val done = withTimeoutOrNull(IDLE_PREFETCH_TIMEOUT_MS) { sync.state.first { it.sync == SyncState.Live || it.sync == SyncState.Failed } }
          if (done == null || done.sync != SyncState.Live) {
            if (sync.viewers == 0 && removeThread(id, sync)) sync.stop()
            if (done == null) return@launch
          } else {
            val evicted = evictExcessWarm()
            for (old in evicted) old.stop()
          }
        }
      }
  }

  private fun pickIdlePrefetchCandidates(): List<ThreadListRow> {
    val rows = shell.rows.value
    if (rows.isEmpty()) return emptyList()
    return rows
      .filter { it.section != ThreadListSection.Settled && it.section != ThreadListSection.Snoozed }
      .sortedWith(compareBy<ThreadListRow>({ prefetchPriority(it) }, { -it.updatedAtEpochMs }))
      .take(idlePrefetchLimit)
  }

  private fun prefetchPriority(row: ThreadListRow): Int =
    when {
      row.status == RowStatus.Approval || row.status == RowStatus.Input || row.status == RowStatus.NeedsYou -> 0
      row.unread -> 1
      row.pinned || row.status == RowStatus.Working || row.status == RowStatus.Preparing -> 2
      else -> 3
    }

  /** Points this environment at a fresh pairing: new address and metadata, and a new connection. */
  fun repoint(origin: String, label: String, capabilities: JsonObject) {
    this.origin = origin
    this.label = label
    this.capabilities = capabilities
    link.restart()
  }

  /** Sends a command on the live connection only; a command that must not replay later never waits for one. */
  suspend fun callLive(tag: String, payload: JsonObject): kotlinx.serialization.json.JsonElement {
    val session = link.session.value?.takeIf { it.isOpen } ?: throw NotConnected()
    return session.call(tag, payload)
  }

  fun supports(capability: String): Boolean = (capabilities[capability] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

  fun negotiatedAckWindow(): Int = (capabilities.long("socketAckWindow")?.toInt() ?: 1).coerceIn(1, 4)

  suspend fun credential(): Credential? = credentials.load(environmentId)

  suspend fun authorizedGet(pathAndQuery: String): String = authorized("GET", pathAndQuery, null)

  /** HTTP on the origin the stored credential was issued for, the same one the socket uses. */
  suspend fun authorized(method: String, pathAndQuery: String, body: String?): String {
    val credential = credential() ?: throw HttpFailure(401, "")
    return authorized(credential, method, pathAndQuery, body)
  }

  suspend fun authorized(credential: Credential, method: String, pathAndQuery: String, body: String?): String {
    val url = credential.origin + pathAndQuery
    val headers = authorizer.headers(credential, method, url) + ("x-t3-orchestration-protocol" to ORCHESTRATION_PROTOCOL.toString())
    val response = withContext(Dispatchers.IO) { http.execute(HttpRequest(method, url, headers, body, if (body != null) "application/json" else null)) }
    if (response.code !in 200..299) throw HttpFailure(response.code, response.body)
    return response.body
  }

  suspend fun fetchHistory(threadId: String, cursor: String, view: String = "activity"): JsonObject {
    val query =
      if (view == "work") {
        "cursor=${encodeSegment(cursor)}&view=work&compactIds=1&dedupeBodies=1&compactItemBodies=1"
      } else {
        "cursor=${encodeSegment(cursor)}&view=${encodeSegment(view)}&compactIds=1&dedupeBodies=1&compactItemBodies=1&deferWork=1&deferTurns=1"
      }
    val body = authorizedGet("/api/orchestration/threads/${encodeSegment(threadId)}/history?$query")
    return WireJson.parseToJsonElement(body) as JsonObject
  }

  private fun encodeSegment(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
      val code = byte.toInt() and 0xff
      val char = code.toChar()
      if (code < 128 && (char.isLetterOrDigit() || char == '-' || char == '_' || char == '.' || char == '~')) append(char)
      else {
        append('%')
        append("0123456789ABCDEF"[code shr 4])
        append("0123456789ABCDEF"[code and 0xf])
      }
    }
  }

  private companion object {
    const val IDLE_PREFETCH_TIMEOUT_MS = 5_000L
  }
}
