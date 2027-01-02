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
fun CoreDispatchers.Companion.production(): CoreDispatchers {
  val background = Dispatchers.Default.limitedParallelism(2)
  return CoreDispatchers(
    engine = EngineDispatchers(
      engine = Dispatchers.Default.limitedParallelism(2),
      owners = Dispatchers.Default.limitedParallelism(2),
      decode = Dispatchers.Default.limitedParallelism(2),
      background = background,
    ).apply { encode = cacheEncoder },
    storage = StorageDispatchers(Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1)),
    registry = Dispatchers.Default.limitedParallelism(1),
    files = Dispatchers.Default.limitedParallelism(2),
    background = background,
  )
}
