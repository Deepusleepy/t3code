package dev.deepu.fast.core.persist

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope

internal suspend fun CacheStore.manifest(owner: Owner, thread: ThreadId): ThreadManifest? = manifests(owner)[thread]

internal suspend fun CacheStore.paint(owner: Owner, thread: ThreadId): Blob? = paint(owner, thread) { it.state }

internal suspend fun <T> CacheStore.paint(owner: Owner, thread: ThreadId, decode: (StoredPaint) -> T): T? =
  coroutineScope {
    val read = CompletableDeferred<T?>()
    readPaintAsync(owner, thread, this, { read.completeExceptionally(it) }, decode) { read.complete(it) }
    read.await()
  }

internal suspend fun CacheStore.shell(owner: Owner): StoredShell? =
  coroutineScope {
    val read = CompletableDeferred<StoredShell?>()
    readShellAsync(owner, this) { result -> result.fold(read::complete, read::completeExceptionally) }
    read.await()
  }
