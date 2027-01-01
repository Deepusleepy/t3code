package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.persist.StorageDispatchers
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher

private val cacheEncoder = Executors.newSingleThreadExecutor { task ->
  Thread(task, "Cache encoder").apply {
    isDaemon = true
    priority = Thread.MIN_PRIORITY
  }
}.asCoroutineDispatcher()

/** The one set of dispatchers for the whole process, shared by every engine. */
fun CoreDispatchers.Companion.production(): CoreDispatchers =
  CoreDispatchers(
    engine = EngineDispatchers(Dispatchers.Default.limitedParallelism(1), Dispatchers.Default.limitedParallelism(2), Dispatchers.Default.limitedParallelism(1)).apply { encode = cacheEncoder },
    storage = StorageDispatchers(Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1)),
    registry = Dispatchers.Default.limitedParallelism(1),
    files = Dispatchers.Default.limitedParallelism(2),
  )
