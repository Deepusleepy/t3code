package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.persist.StorageDispatchers
import kotlinx.coroutines.Dispatchers

/** The one set of dispatchers for the whole process, shared by every engine. */
fun CoreDispatchers.Companion.production(): CoreDispatchers =
  CoreDispatchers(
    engine = EngineDispatchers(Dispatchers.Default.limitedParallelism(1), Dispatchers.Default.limitedParallelism(2), Dispatchers.Default.limitedParallelism(1)),
    storage = StorageDispatchers(Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1), Dispatchers.IO.limitedParallelism(1)),
    registry = Dispatchers.Default.limitedParallelism(1),
    files = Dispatchers.Default.limitedParallelism(2),
  )
