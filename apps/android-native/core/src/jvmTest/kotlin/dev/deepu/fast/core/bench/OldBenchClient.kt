package dev.deepu.fast.core.bench

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.DefaultFastClient
import dev.deepu.fast.core.PairResult
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.ThreadSession
import dev.deepu.fast.core.auth.CredentialStore
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.sync.Backoff
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

internal class OldBenchClient(
  private val sqlite: SQLiteDriver,
  private val dbPath: String,
  private val credentials: CredentialStore,
  private val pairUrl: String,
) : BenchClient {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val transport = OkHttpTransport()
  private val client =
    DefaultFastClient(
      openDatabase = { Database.open(sqlite, dbPath) },
      credentials = credentials,
      http = transport,
      sockets = transport,
      deriver = DefaultFeedDeriver(),
      scope = scope,
      monotonicMs = { System.nanoTime() / 1_000_000L },
      wallClockMs = System::currentTimeMillis,
      liveness = Liveness(idleBeforePingMs = 30_000, pingEveryMs = 30_000, inboundTimeoutMs = 60_000),
      backoff = Backoff(initialMs = 50, maxMs = 500),
    )
  private val sessions = HashMap<ThreadRef, ThreadSession>()

  override suspend fun seed(plan: SeedPlan) {
    client.start()
    assertIs<PairResult.Paired>(client.pair(pairUrl))
    client.threadList.await("seed list live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
    for (ref in plan.cached) {
      val session = client.openThread(ref)
      session.state.await("seed ${ref.threadId.value} live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
      session.close()
    }
    client.onBackground()
    delay(250)
  }

  override suspend fun start() {
    client.start()
    client.threadList.await("first paint") { it.rows.isNotEmpty() }
  }

  override suspend fun awaitLive() {
    client.threadList.await("list live") { it.sync == SyncState.Live }
  }

  override suspend fun awaitList(titlePrefix: String) {
    client.threadList.await("list shows $titlePrefix") { list -> list.sync == SyncState.Live && list.rows.any { it.title.startsWith(titlePrefix) } }
  }

  override fun touchDown(ref: ThreadRef) = client.prefetch(ref)

  override fun cancelTouch(ref: ThreadRef) = Unit

  override suspend fun open(ref: ThreadRef) {
    val session = client.openThread(ref)
    sessions[ref] = session
    session.state.await("${ref.threadId.value} first paint") { it.rows.isNotEmpty() }
  }

  override suspend fun awaitThreadLive(ref: ThreadRef) {
    session(ref).state.await("${ref.threadId.value} live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
  }

  override suspend fun awaitRow(ref: ThreadRef, sentinel: String) {
    session(ref).state.await("${ref.threadId.value} shows $sentinel") { state ->
      state.rows.any { row ->
        when (row) {
          is UserMessageRow -> row.text.contains(sentinel)
          is AssistantMessageRow -> row.blocks.toString().contains(sentinel)
          else -> false
        }
      }
    }
  }

  override suspend fun loadOlder(ref: ThreadRef) {
    val state = session(ref).state
    val before = state.value.rows.size
    session(ref).loadOlder()
    state.await("${ref.threadId.value} older loaded") { it.rows.size > before && it.history != HistoryState.LoadingOlder }
  }

  override fun release(ref: ThreadRef) {
    sessions.remove(ref)?.close()
  }

  override fun lifecycle(event: BenchLifecycle) =
    when (event) {
      BenchLifecycle.Foreground -> client.onForeground()
      BenchLifecycle.Background -> client.onBackground()
    }

  override fun rowTexts(ref: ThreadRef): List<String> =
    session(ref).state.value.rows.mapNotNull { row ->
      when (row) {
        is UserMessageRow -> row.text
        is AssistantMessageRow -> row.blocks.toString()
        else -> null
      }
    }

  override fun published(ref: ThreadRef): Flow<Long> = session(ref).state.drop(1).map { System.nanoTime() }

  private fun session(ref: ThreadRef): ThreadSession = sessions[ref] ?: error("${ref.threadId.value} is not open")

  override fun close() = runBlocking {
    for (session in sessions.values) session.close()
    sessions.clear()
    scope.coroutineContext[Job]!!.cancelAndJoin()
    transport.client.dispatcher.executorService.shutdown()
    transport.client.connectionPool.evictAll()
  }
}
