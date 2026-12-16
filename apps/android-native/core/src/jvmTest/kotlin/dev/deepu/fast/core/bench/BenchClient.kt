package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.flow.Flow

enum class BenchLifecycle { Foreground, Background }

/** What a side stores before the measured part: the threads it opens and releases, and the drafts it types into them. */
class SeedPlan(val cached: List<ThreadRef>, val drafts: Map<ThreadRef, String>)

internal interface BenchClient : AutoCloseable {
  suspend fun seed(plan: SeedPlan)

  suspend fun start()

  suspend fun awaitLive()

  suspend fun awaitList(titlePrefix: String)

  fun touchDown(ref: ThreadRef)

  fun touchDownImmediate(ref: ThreadRef) = touchDown(ref)

  fun cancelTouch(ref: ThreadRef)

  suspend fun open(ref: ThreadRef)

  suspend fun awaitThreadLive(ref: ThreadRef)

  suspend fun awaitRow(ref: ThreadRef, sentinel: String)

  suspend fun loadOlder(ref: ThreadRef)

  fun release(ref: ThreadRef)

  fun lifecycle(event: BenchLifecycle)

  fun rowTexts(ref: ThreadRef): List<String>

  fun published(ref: ThreadRef): Flow<Long>
}

internal fun interface BenchSide {
  fun client(dir: java.io.File, wallClockOffsetMs: Long): BenchClient
}
