package dev.deepu.fast.core.bench

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.engine.AheadLimits
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.net.NoDelaySocketFactory
import dev.deepu.fast.core.net.OkHttpTransport
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.CoreDispatchers
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.ScreenScript
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.runtime.production
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

enum class BenchLifecycle { Foreground, Background }

/** What the client stores before the measured part: the threads it opens and releases, and the drafts it types into them. */
class SeedPlan(val cached: List<ThreadRef>, val drafts: Map<ThreadRef, String>)

@OptIn(ExperimentalCoroutinesApi::class)
internal class BenchClient(
  sqlite: SQLiteDriver,
  dir: File,
  vault: SecretVault,
  private val pairUrl: String,
  wallClockOffsetMs: Long,
  bounds: EngineBounds = EngineBounds(),
  ahead: AheadLimits = AheadLimits(threads = 0, threadsMetered = 0),
) : AutoCloseable {
  private val ui = Dispatchers.Default.limitedParallelism(1)
  private val scope = CoroutineScope(SupervisorJob())
  private val transport =
    OkHttpTransport(
      OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)
        .socketFactory(NoDelaySocketFactory())
        .dns(object : okhttp3.Dns {
          override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        })
        .build()
    )
  val errors: MutableList<Throwable> = java.util.Collections.synchronizedList(ArrayList())
  private val skippedMs = AtomicLong(0)
  private val core: T3Core =
    T3Core(
      CorePlatform(
        driver = sqlite,
        paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path),
        files = JvmDatabaseFiles,
        fileExists = { File(it).exists() },
        vault = vault,
        proofKeys = SealedProofKeys(vault),
        sockets = transport,
        http = transport,
        scope = scope,
        dispatchers = CoreDispatchers.production(),
        nowMs = { System.currentTimeMillis() + wallClockOffsetMs + skippedMs.get() },
        elapsedMs = { System.nanoTime() / 1_000_000L + skippedMs.get() },
        newId = { UUID.randomUUID().toString() },
        onError = { errors += it },
        appBuild = { "test" },
        bounds = bounds,
        ahead = ahead,
      )
    )
  private val screens = ConcurrentHashMap<ThreadRef, Screen>()
  private val touchLock = Any()
  private val pendingTouch = HashMap<ThreadRef, Job>()
  private val touched = HashMap<ThreadRef, ThreadHandle>()
  @Volatile private var inFront = true

  private class Screen(val script: ScreenScript, val stamps: MutableSharedFlow<Long>)

  suspend fun seed(plan: SeedPlan) {
    core.start()
    core.startup.await("ready") { it is Startup.Ready }
    assertIs<PairResult.Paired>(core.pair(pairUrl))
    core.threads.await("seed list") { it.rows.isNotEmpty() }
    awaitLive()
    for (ref in plan.cached) {
      open(ref)
      awaitThreadLive(ref)
      release(ref)
    }
    for ((ref, text) in plan.drafts) {
      val screen = withContext(ui) { ScreenScript(core.thread(ref), CoroutineScope(scope.coroutineContext + ui), recording = false) }
      screen.handle.model.await("${ref.threadId.value} draft target") { it.status == ThreadStatus.Current }
      withContext(ui) {
        screen.type(text)
        screen.leave()
      }
    }
    lifecycle(BenchLifecycle.Background)
    delay(250)
  }

  suspend fun start(paired: Boolean = true) {
    core.start()
    core.startup.await("ready") { it is Startup.Ready }
    if (paired) core.threads.await("first paint") { it.rows.isNotEmpty() }
  }

  suspend fun awaitOnline() {
    core.environments.await("socket online") { it.singleOrNull()?.link == LinkStatus.Online }
  }

  suspend fun awaitLive() {
    withTimeout(TIMEOUT_MS) {
      while (!listIsLive()) {
        core.environments.first { envs -> envs.isNotEmpty() && envs.all { it.link == LinkStatus.Online } }
        for (engine in (core as Registry).engines) engine.shell.first { it.freshness == Freshness.Current }
      }
    }
  }

  suspend fun awaitList(titlePrefix: String) {
    withTimeout(TIMEOUT_MS) {
      awaitLive()
      core.threads.first { list -> list.rows.any { it.title?.startsWith(titlePrefix) == true } }
      awaitLive()
    }
  }

  fun unmetered() = core.metered(false)

  val resident: Set<String>
    get() = (core as Registry).engines.flatMapTo(HashSet()) { engine -> engine.owners.map { it.thread.value } }

  /** A finger that rests [forMs] on a row, as the app reports it. The caller opens the thread when it lifts. */
  suspend fun press(ref: ThreadRef, forMs: Long) {
    core.touched()
    core.prefetch(ref)
    touchDown(ref)
    delay(forMs)
  }

  fun touchDown(ref: ThreadRef) {
    val stale: ThreadHandle?
    synchronized(touchLock) {
      pendingTouch.remove(ref)?.cancel()
      stale = touched.remove(ref)
      var job: Job? = null
      val warmAtNs = System.nanoTime() + WARM_AFTER_MS * 1_000_000L
      job =
        scope.launch(Dispatchers.IO) {
          while (true) {
            val rem = warmAtNs - System.nanoTime()
            if (rem <= 0L) break
            if (!kotlinx.coroutines.currentCoroutineContext()[Job]!!.isActive) return@launch
            if (rem > 2_000_000L) delay(1L)
            else LockSupport.parkNanos(rem.coerceAtMost(250_000L))
          }
          if (!kotlinx.coroutines.currentCoroutineContext()[Job]!!.isActive) return@launch
          val handle = core.thread(ref)
          val drop =
            synchronized(touchLock) {
              if (pendingTouch[ref] === job) {
                pendingTouch.remove(ref)
                touched[ref] = handle
                false
              } else {
                true
              }
            }
          if (drop) handle.close()
        }
      pendingTouch[ref] = job
    }
    stale?.close()
  }

  fun touchDownImmediate(ref: ThreadRef) {
    val stale: ThreadHandle?
    val handle = core.thread(ref)
    synchronized(touchLock) {
      pendingTouch.remove(ref)?.cancel()
      stale = touched.put(ref, handle)
    }
    stale?.close()
  }

  fun cancelTouch(ref: ThreadRef) {
    val stale: ThreadHandle?
    synchronized(touchLock) {
      pendingTouch.remove(ref)?.cancel()
      stale = touched.remove(ref)
    }
    stale?.close()
  }

  suspend fun open(ref: ThreadRef) {
    val warm: ThreadHandle?
    synchronized(touchLock) {
      pendingTouch.remove(ref)?.cancel()
      warm = touched.remove(ref)
    }
    val handle = warm ?: core.thread(ref)
    val stamps = MutableSharedFlow<Long>(extraBufferCapacity = 65_536)
    val script = ScreenScript(handle, CoroutineScope(scope.coroutineContext + ui), recording = false, inFront = inFront) { stamps.tryEmit(System.nanoTime()) }
    screens[ref] = Screen(script, stamps)
    handle.model.await("${ref.threadId.value} first paint") { it.rows.isNotEmpty() }
  }

  /** Both clocks jump, as they do for a process that was away for [ms]. Timers already running do not. */
  fun skip(ms: Long) {
    skippedMs.addAndGet(ms)
  }

  fun network(event: NetworkEvent) = core.network(event)

  suspend fun pair(url: String): EnvironmentId = assertIs<PairResult.Paired>(core.pair(url)).environment

  suspend fun awaitLink(host: EnvironmentId, online: Boolean) {
    core.environments.await("${host.value} online=$online") { all -> all.any { it.id == host && (it.link == LinkStatus.Online) == online } }
  }

  fun shownModels(ref: ThreadRef): Flow<ThreadModel>? = screens[ref]?.script?.handle?.model

  suspend fun awaitThread(ref: ThreadRef, what: String, shown: (ThreadModel) -> Boolean): ThreadModel =
    screen(ref).script.handle.model.await("${ref.threadId.value} $what", done = shown)

  suspend fun awaitListOf(host: EnvironmentId, what: String, shown: (List<ThreadListRow>) -> Boolean): List<ThreadListRow> {
    val engine = (core as Registry).engines.first { it.owner.env == host }
    return withTimeoutOrNull(TIMEOUT_MS) {
      combine(engine.shell, core.threads) { shell, list -> list.rows.filter { it.ref.environmentId == host }.takeIf { shell.freshness == Freshness.Current && shown(it) } }.filterNotNull().first()
    } ?: error("timed out waiting for the list of ${host.value}: $what; freshness ${engine.shell.value.freshness}; errors $errors")
  }

  suspend fun awaitThreadLive(ref: ThreadRef) {
    screen(ref).script.handle.model.await("${ref.threadId.value} live") { it.status == ThreadStatus.Current && it.rows.isNotEmpty() }
  }

  suspend fun awaitRow(ref: ThreadRef, sentinel: String) {
    screen(ref).script.handle.model.await("${ref.threadId.value} shows $sentinel") { model ->
      model.rows.any { row ->
        when (row) {
          is UserMessageRow -> row.text.contains(sentinel)
          is AssistantMessageRow -> row.text.toString().contains(sentinel)
          else -> false
        }
      }
    }
  }

  suspend fun loadOlder(ref: ThreadRef) {
    val model = screen(ref).script.handle.model
    val before = model.value.rows.size
    screen(ref).script.handle.loadOlder()
    model.await("${ref.threadId.value} older loaded") { it.rows.size > before && it.older != OlderHistory.Loading }
  }

  fun release(ref: ThreadRef) {
    val screen = screens.remove(ref) ?: return
    runBlocking(ui) { screen.script.leave() }
  }

  fun lifecycle(event: BenchLifecycle) {
    runBlocking(ui) {
      when (event) {
        BenchLifecycle.Foreground -> {
          inFront = true
          core.lifecycle(AppLifecycle.Foreground)
          for (screen in screens.values) screen.script.returnToFront()
        }
        BenchLifecycle.Background -> {
          inFront = false
          for (screen in screens.values) screen.script.leaveFront()
          core.lifecycle(AppLifecycle.Background)
        }
      }
    }
  }

  fun rowTexts(ref: ThreadRef): List<String> =
    screen(ref).script.handle.model.value.rows.mapNotNull { row ->
      when (row) {
        is UserMessageRow -> row.text
        is AssistantMessageRow -> row.text.toString()
        else -> null
      }
    }

  fun published(ref: ThreadRef): Flow<Long> = screen(ref).stamps

  private fun screen(ref: ThreadRef): Screen = screens[ref] ?: error("${ref.threadId.value} is not open")

  private fun listIsLive(): Boolean =
    core.environments.value.isNotEmpty() && core.environments.value.all { it.link == LinkStatus.Online } &&
      (core as Registry).engines.all { it.shell.value.freshness == Freshness.Current }

  private suspend fun <T> StateFlow<T>.await(what: String, done: (T) -> Boolean): T =
    try {
      withTimeout(TIMEOUT_MS) { first(done) }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
      error("timed out waiting for $what; last ${describe(value)}; errors $errors")
    }

  private fun describe(value: Any?): String =
    when (value) {
      is ThreadModel -> "status=${value.status} rows=${value.rows.size} older=${value.older}"
      else -> value.toString()
    }

  override fun close() = runBlocking {
    val leftover: List<ThreadHandle>
    synchronized(touchLock) {
      for (job in pendingTouch.values) job.cancel()
      pendingTouch.clear()
      leftover = touched.values.toList()
      touched.clear()
    }
    withContext(ui) {
      for (screen in screens.values) screen.script.leave()
      for (handle in leftover) handle.close()
    }
    screens.clear()
    scope.coroutineContext[Job]!!.cancelAndJoin()
    transport.client.dispatcher.executorService.shutdown()
    transport.evictIdleConnections()
  }

  private companion object {
    val TIMEOUT_MS = if (System.getProperty("fast.benchSlow") == "true") 240_000L else 120_000L
    const val WARM_AFTER_MS = 30L
  }
}
