package dev.deepu.fast.core.bench

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.CoreDispatchers
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.LinkStatus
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
import java.util.concurrent.Executors
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The new runtime as the app drives it: one [T3Core] over OkHttp and SQLite files, every screen a
 * [ScreenScript] collected on one thread that stands in for the main thread. A screen reports
 * `presented` only between [open] and [release] and only while the app is in front; a touched-down
 * handle reports nothing, so no benchmark visit or retention comes from a screen the user never saw.
 */
internal class NewBenchClient(
  sqlite: SQLiteDriver,
  dir: File,
  vault: SecretVault,
  private val pairUrl: String,
  wallClockOffsetMs: Long,
) : BenchClient {
  private val uiLazy = lazy { Executors.newSingleThreadExecutor { Thread(it, "bench-ui").apply { isDaemon = true } }.asCoroutineDispatcher() }
  private val ui get() = uiLazy.value
  private val scope = CoroutineScope(SupervisorJob())
  private val transport = OkHttpTransport()
  val errors: MutableList<Throwable> = java.util.Collections.synchronizedList(ArrayList())
  private val core: T3Core =
    T3Core(
      CorePlatform(
        driver = sqlite,
        paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path, File(dir, "fast.db").path),
        files = JvmDatabaseFiles,
        fileExists = { File(it).exists() },
        vault = vault,
        legacySecrets = null,
        sockets = transport,
        http = transport,
        scope = scope,
        dispatchers = CoreDispatchers.production(),
        nowMs = { System.currentTimeMillis() + wallClockOffsetMs },
        elapsedMs = { System.nanoTime() / 1_000_000L },
        newId = { UUID.randomUUID().toString() },
        onError = { errors += it },
        bounds = EngineBounds(),
      )
    )
  private val screens = ConcurrentHashMap<ThreadRef, Screen>()
  private val touched = ConcurrentHashMap<ThreadRef, ThreadHandle>()
  @Volatile private var inFront = true

  private class Screen(val script: ScreenScript, val stamps: MutableSharedFlow<Long>)

  override suspend fun seed(plan: SeedPlan) {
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

  override suspend fun start() {
    core.start()
    core.startup.await("ready") { it is Startup.Ready }
    core.threads.await("first paint") { it.rows.isNotEmpty() }
  }

  override suspend fun awaitLive() {
    withTimeout(TIMEOUT_MS) {
      while (!listIsLive()) delay(1)
    }
  }

  override suspend fun awaitList(titlePrefix: String) {
    withTimeout(TIMEOUT_MS) {
      while (!listIsLive() || core.threads.value.rows.none { it.title?.startsWith(titlePrefix) == true }) delay(1)
    }
  }

  override fun touchDown(ref: ThreadRef) {
    touched.remove(ref)?.close()
    touched[ref] = core.thread(ref)
  }

  override fun cancelTouch(ref: ThreadRef) {
    touched.remove(ref)?.close()
  }

  override suspend fun open(ref: ThreadRef) {
    val handle = touched.remove(ref) ?: core.thread(ref)
    val stamps = MutableSharedFlow<Long>(extraBufferCapacity = 65_536)
    val script = ScreenScript(handle, CoroutineScope(scope.coroutineContext + ui), recording = false, inFront = inFront) { stamps.tryEmit(System.nanoTime()) }
    screens[ref] = Screen(script, stamps)
    handle.model.await("${ref.threadId.value} first paint") { it.rows.isNotEmpty() }
  }

  override suspend fun awaitThreadLive(ref: ThreadRef) {
    screen(ref).script.handle.model.await("${ref.threadId.value} live") { it.status == ThreadStatus.Current && it.rows.isNotEmpty() }
  }

  override suspend fun loadOlder(ref: ThreadRef) {
    val model = screen(ref).script.handle.model
    val before = model.value.rows.size
    screen(ref).script.handle.loadOlder()
    model.await("${ref.threadId.value} older loaded") { it.rows.size > before && it.older != OlderHistory.Loading }
  }

  override fun release(ref: ThreadRef) {
    val screen = screens.remove(ref) ?: return
    runBlocking(ui) { screen.script.leave() }
  }

  override fun lifecycle(event: BenchLifecycle) {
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

  override fun rowTexts(ref: ThreadRef): List<String> =
    screen(ref).script.handle.model.value.rows.mapNotNull { row ->
      when (row) {
        is UserMessageRow -> row.text
        is AssistantMessageRow -> row.text.toString()
        else -> null
      }
    }

  override fun published(ref: ThreadRef): Flow<Long> = screen(ref).stamps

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
    if (uiLazy.isInitialized()) {
      withContext(ui) {
        for (screen in screens.values) screen.script.leave()
        for (handle in touched.values) handle.close()
      }
    } else {
      for (handle in touched.values) handle.close()
    }
    screens.clear()
    touched.clear()
    scope.coroutineContext[Job]!!.cancelAndJoin()
    if (uiLazy.isInitialized()) ui.close()
    transport.client.dispatcher.executorService.shutdown()
    transport.client.connectionPool.evictAll()
  }

  private companion object {
    const val TIMEOUT_MS = 15_000L
  }
}
