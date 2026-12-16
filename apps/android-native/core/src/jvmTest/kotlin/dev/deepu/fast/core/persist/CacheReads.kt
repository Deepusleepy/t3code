package dev.deepu.fast.core.persist

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope

internal object RawPaint : BlobCodec<Blob> {
  override fun encode(value: Blob) = value

  override fun decode(blob: Blob) = blob
}

internal suspend fun CacheStore.manifest(owner: Owner, thread: ThreadId): ThreadManifest? = manifests(owner)[thread]

internal suspend fun CacheStore.paint(owner: Owner, thread: ThreadId): Blob? = paint(owner, thread, RawPaint)

internal suspend fun <T> CacheStore.paint(owner: Owner, thread: ThreadId, codec: BlobCodec<T>): T? =
  coroutineScope {
    val read = CompletableDeferred<T?>()
    readPaintAsync(owner, thread, codec, this, { read.completeExceptionally(it) }) { read.complete(it) }
    read.await()
  }

internal suspend fun CacheStore.shell(owner: Owner): StoredShell? =
  coroutineScope {
    val read = CompletableDeferred<StoredShell?>()
    readShellAsync(owner, this) { row, failure -> if (failure != null) read.completeExceptionally(failure) else read.complete(row) }
    read.await()
  }
