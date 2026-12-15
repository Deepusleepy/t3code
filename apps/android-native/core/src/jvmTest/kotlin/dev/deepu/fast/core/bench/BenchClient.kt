package dev.deepu.fast.core.bench

import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.flow.Flow

enum class BenchLifecycle { Foreground, Background }

/** What a side stores before the measured part: the threads it opens and releases, and the drafts it types into them. */
class SeedPlan(val cached: List<ThreadRef>, val drafts: Map<ThreadRef, String>)

/**
 * One runtime as the benchmark drives it, through that runtime's own public path. A side is built
 * once to seed and once per measured scenario, always on the same files.
 */
internal interface BenchClient : AutoCloseable {
  suspend fun seed(plan: SeedPlan)

  /** Returns when the cached list is painted. */
  suspend fun start()

  /** The list is current on this socket. */
  suspend fun awaitLive()

  /** The live list shows a row whose title starts with [titlePrefix]. */
  suspend fun awaitList(titlePrefix: String)

  fun touchDown(ref: ThreadRef)

  fun cancelTouch(ref: ThreadRef)

  /** Returns at first paint. From here until [release] its frames count as drawn. */
  suspend fun open(ref: ThreadRef)

  suspend fun awaitThreadLive(ref: ThreadRef)

  suspend fun loadOlder(ref: ThreadRef)

  fun release(ref: ThreadRef)

  fun lifecycle(event: BenchLifecycle)

  fun rowTexts(ref: ThreadRef): List<String>

  /** One [System.nanoTime] per published screen state of an open thread. */
  fun published(ref: ThreadRef): Flow<Long>
}

/** Builds a side's client on the files in [dir]. [wallClockOffsetMs] moves its wall clock, for the aged start. */
internal fun interface BenchSide {
  fun client(dir: java.io.File, wallClockOffsetMs: Long): BenchClient
}
