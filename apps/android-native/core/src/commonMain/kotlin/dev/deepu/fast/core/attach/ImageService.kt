package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.AttachmentResource
import dev.deepu.fast.core.lane.wire.AttachmentUrlQuery
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.UploadSlotQuery
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.outbox.Uploader
import dev.deepu.fast.core.persist.UserStore
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Images on this device: the composers that hold them, putting them on a host, and finding a file that shows any image a
 * transcript names. A host's upload id is reused only while the host surely still keeps it; otherwise the bytes go again,
 * which costs bandwidth and never correctness.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ImageService(
  private val store: () -> UserStore?,
  private val blobs: Blobs,
  private val port: (EnvironmentId) -> HostPort?,
  private val origin: (EnvironmentId) -> String?,
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val newId: () -> String,
  private val onError: (Throwable) -> Unit,
) {
  private data class TrayState(val loaded: List<LocalImage>?, val hidden: Set<String>) {
    val visible: List<LocalImage>
      get() = loaded.orEmpty().let { all -> if (hidden.isEmpty()) all else all.filter { it.id !in hidden } }
  }

  private class Tray {
    val state = MutableStateFlow(TrayState(null, emptySet()))
    val visible = MutableStateFlow<List<LocalImage>>(emptyList())
  }

  private val trays = AtomicReference<Map<ImageSlot, Tray>>(emptyMap())
  private val writes = Mutex()
  private val fetches = AtomicReference<Map<String, Deferred<ImageFile?>>>(emptyMap())

  /** The images [slot] shows, in order. Images a send took leave at once and come back if the send did not store them. */
  fun tray(slot: ImageSlot): StateFlow<List<LocalImage>> {
    val tray = trayOf(slot)
    if (tray.state.value.loaded == null) scope.launch { written(slot) { _, _ -> } }
    return tray.visible.asStateFlow()
  }

  /** Takes [image] into [slot], or deletes its files when it cannot: an image the host could not take, a full slot, or [allowed] saying no once it is the slot's turn. */
  fun attach(slot: ImageSlot, image: PreparedImage, allowed: () -> Boolean = { true }) = attach(image) { slot.takeIf { allowed() } }

  private fun attach(image: PreparedImage, slotOf: () -> ImageSlot?) {
    scope.launch {
      locked { user ->
        val slot = slotOf()
        val tray = slot?.let { loaded(user, it) }
        val local = LocalImage(ImageRules.LOCAL_PREFIX + newId(), image.name, image.mimeType, image.sizeBytes, image.width, image.height, image.path, image.thumbPath)
        if (tray != null && ImageRules.accepts(image) && user.addImage(slot, local, nowMs())) {
          change(tray) { it.copy(loaded = it.loaded.orEmpty() + local) }
        } else {
          drop(image.path, image.thumbPath)
        }
      }
    }
  }

  fun detach(slot: ImageSlot, id: String, allowed: () -> Boolean = { true }) {
    scope.launch {
      written(slot) { user, tray ->
        val image = tray.state.value.loaded?.firstOrNull { it.id == id } ?: return@written
        if (!allowed() || !user.removeImage(slot, id)) return@written
        change(tray) { it.copy(loaded = it.loaded.orEmpty().filter { held -> held.id != id }) }
        drop(image.path, image.thumbPath)
      }
    }
  }

  /** A send took [ids]: they leave the composer now. */
  fun hide(slot: ImageSlot, ids: List<String>) {
    if (ids.isNotEmpty()) change(trayOf(slot)) { it.copy(hidden = it.hidden + ids) }
  }

  /** The send that took [ids] ended: stored with its message when [taken], otherwise they show again. */
  fun settle(slot: ImageSlot, ids: List<String>, taken: Boolean) {
    if (ids.isEmpty()) return
    change(trayOf(slot)) { state -> state.copy(loaded = if (taken) state.loaded?.filter { it.id !in ids } else state.loaded, hidden = state.hidden - ids.toSet()) }
  }

  /** Reads [slot] again from the store, after a move outside this service. */
  fun reload(slot: ImageSlot) {
    scope.launch { written(slot) { user, tray -> change(tray) { it.copy(loaded = user.images(slot)) } } }
  }

  /** The new-thread draft's images, bound to this service. */
  val launch: LaunchImages =
    object : LaunchImages {
      override val tray: StateFlow<List<LocalImage>> = this@ImageService.tray(ImageSlot.Launch)

      override val kept: StateFlow<List<LocalImage>> = this@ImageService.tray(ImageSlot.Kept)

      override fun attach(image: PreparedImage, open: () -> Boolean) = this@ImageService.attach(image) { if (open()) ImageSlot.Launch else ImageSlot.Kept }

      override fun detach(id: String, allowed: () -> Boolean) = this@ImageService.detach(ImageSlot.Launch, id, allowed)

      override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome =
        if (ids.isEmpty()) UploadOutcome.Uploaded(emptyMap()) else this@ImageService.upload(env, ids)

      override suspend fun started(env: EnvironmentId, messageId: String, uploadIds: List<String>) {
        if (uploadIds.isEmpty()) return
        written(ImageSlot.Launch) { user, tray ->
          val moved = user.claimLaunch(env, messageId, uploadIds).toSet()
          change(tray) { state -> state.copy(loaded = state.loaded?.filter { it.id !in moved }) }
        }
      }

      override fun unkeep() {
        scope.launch {
          locked { user ->
            if (!user.unkeep()) return@locked
            val joined = user.images(ImageSlot.Launch)
            change(trayOf(ImageSlot.Launch)) { it.copy(loaded = joined) }
            change(trayOf(ImageSlot.Kept)) { it.copy(loaded = emptyList()) }
          }
        }
      }

      override fun reopened() {
        scope.launch { written(ImageSlot.Launch) { user, _ -> user.clearUploads(ImageSlot.Launch) } }
      }

      override fun discarded() {
        scope.launch {
          locked { user ->
            for (slot in LAUNCH_SLOTS) {
              for (image in user.dropImages(slot)) drop(image.path, image.thumbPath)
              change(loaded(user, slot)) { it.copy(loaded = emptyList(), hidden = emptySet()) }
            }
          }
        }
      }
    }

  fun uploader(env: EnvironmentId): Uploader = Uploader { _, ids -> upload(env, ids) }

  /** Puts [ids] on [env], reusing what an earlier upload left there. */
  suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome {
    val user = store() ?: return UploadOutcome.Later
    val stored = user.storedImages(ids)
    val refs = LinkedHashMap<String, AttachmentRef>(ids.size)
    for (id in ids) {
      val held = stored[id] ?: return UploadOutcome.Refused(IMAGE_MISSING)
      val image = held.image
      val kept = held.upload?.takeIf { it.env == env && nowMs() - it.atMs in 0 until REUSE_MS }?.id
      val hostId = kept ?: when (val sent = send(env, image, user)) {
        is Sent.Done -> sent.id
        is Sent.Stopped -> return sent.outcome
      }
      refs[id] = AttachmentRef(ImageRules.WIRE_TYPE, hostId, image.name, image.mimeType, image.sizeBytes)
    }
    return UploadOutcome.Uploaded(refs)
  }

  private sealed interface Sent {
    class Done(val id: String) : Sent

    class Stopped(val outcome: UploadOutcome) : Sent
  }

  private suspend fun send(env: EnvironmentId, image: LocalImage, user: UserStore): Sent {
    if (!blobs.exists(image.path)) return Sent.Stopped(UploadOutcome.Refused(IMAGE_MISSING))
    val lane = port(env) ?: return Sent.Stopped(UploadOutcome.Later)
    val slot =
      when (val minted = lane.call(PlainRpcs.createUploadSlot, UploadSlotQuery(image.name, image.mimeType, image.sizeBytes))) {
        is Outcome.Ok -> minted.value
        Outcome.Offline, Outcome.Unconfirmed -> return Sent.Stopped(UploadOutcome.Later)
        Outcome.NotPermitted -> return Sent.Stopped(UploadOutcome.Refused(NOT_PERMITTED))
        is Outcome.Refused -> return Sent.Stopped(UploadOutcome.Refused(minted.tag))
        is Outcome.Unreadable -> return Sent.Stopped(UploadOutcome.Refused(UNREADABLE))
      }
    repeat(POSTS_PER_SLOT) {
      val base = origin(env) ?: return Sent.Stopped(UploadOutcome.Later)
      val status =
        try {
          blobs.upload(base + slot.relativeUrl, image.mimeType, image.path, image.sizeBytes)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          if (!blobs.exists(image.path)) return Sent.Stopped(UploadOutcome.Refused(IMAGE_MISSING))
          null
        }
      when {
        status == null -> Unit
        status in 200..299 -> {
          user.recordUpload(image.id, env, slot.attachmentId, nowMs())
          return Sent.Done(slot.attachmentId)
        }
        status in RETRIED_STATUSES -> return Sent.Stopped(UploadOutcome.Later)
        else -> return Sent.Stopped(UploadOutcome.Refused("$UPLOAD_STATUS$status"))
      }
    }
    return Sent.Stopped(UploadOutcome.Later)
  }

  /**
   * A file that shows [ref] of a message on [env]: the copy this device sent, the one it downloaded before, or a fresh
   * download. Null when none can be had now; asking again tries again. Concurrent asks for one image share one download.
   */
  suspend fun file(env: EnvironmentId, ref: ImageRef): ImageFile? {
    val user = store() ?: return null
    val own = if (ImageRules.isLocal(ref.attachmentId)) user.image(ref.attachmentId) else user.sentImage(env, ref.messageId, ref.index)
    if (own != null && blobs.exists(own.path)) return ImageFile(own.path, own.thumbPath.takeIf(blobs::exists))
    if (ImageRules.isLocal(ref.attachmentId)) return null
    val name = cacheName(env, ref.attachmentId)
    blobs.cached(name)?.let { return ImageFile(it, null) }
    val mine = CompletableDeferred<ImageFile?>()
    while (true) {
      val now = fetches.load()
      now[name]?.let { return it.await() }
      if (fetches.compareAndSet(now, now + (name to mine))) break
    }
    try {
      mine.complete(download(env, ref.attachmentId, name))
    } catch (failure: Throwable) {
      mine.complete(null)
      if (failure is CancellationException) throw failure
      onError(failure)
    } finally {
      while (true) {
        val now = fetches.load()
        if (now[name] !== mine || fetches.compareAndSet(now, now - name)) break
      }
    }
    return mine.await()
  }

  private suspend fun download(env: EnvironmentId, attachmentId: String, name: String): ImageFile? {
    val lane = port(env) ?: return null
    val asset = lane.call(PlainRpcs.attachmentUrl, AttachmentUrlQuery(AttachmentResource(ATTACHMENT, attachmentId))) as? Outcome.Ok ?: return null
    val base = origin(env) ?: return null
    val path =
      try {
        blobs.download(base + asset.value.relativeUrl, name, ImageRules.MAX_BYTES * 2)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        null
      }
    return path?.let { ImageFile(it, null) }
  }

  /** Drops old sent copies past the cache's size, then every image file no image holds any more. */
  suspend fun sweep() {
    val user = store() ?: return
    val kept = writes.withLock { user.pruneImages(SENT_KEPT_BYTES) }
    blobs.sweep(kept, SWEEP_AGE_MS)
  }

  private fun trayOf(slot: ImageSlot): Tray {
    while (true) {
      val now = trays.load()
      now[slot]?.let { return it }
      val made = Tray()
      if (trays.compareAndSet(now, now + (slot to made))) return made
    }
  }

  private suspend inline fun written(slot: ImageSlot, block: (UserStore, Tray) -> Unit) = locked { user -> block(user, loaded(user, slot)) }

  private suspend inline fun locked(block: (UserStore) -> Unit) {
    val user = store() ?: return
    try {
      writes.withLock { block(user) }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  /** [slot]'s tray, read from the store first if it never was. Only under [writes]. */
  private suspend fun loaded(user: UserStore, slot: ImageSlot): Tray {
    val tray = trayOf(slot)
    if (tray.state.value.loaded == null) change(tray) { it.copy(loaded = user.images(slot)) }
    return tray
  }

  private inline fun change(tray: Tray, block: (TrayState) -> TrayState) {
    while (true) {
      val now = tray.state.value
      if (tray.state.compareAndSet(now, block(now))) break
    }
    while (true) {
      val state = tray.state.value
      tray.visible.value = state.visible
      if (tray.state.value === state) return
    }
  }

  private fun drop(vararg paths: String) {
    for (path in paths) blobs.delete(path)
  }

  internal companion object {
    const val IMAGE_MISSING = "ImageMissing"
    const val NOT_PERMITTED = "NotPermitted"
    const val UNREADABLE = "Unreadable"
    const val UPLOAD_STATUS = "UploadStatus"
    private const val ATTACHMENT = "attachment"

    /** The host deletes an upload no message claimed a day after it arrived. Reusing one only within a quarter of that keeps a send from naming a deleted upload. */
    const val REUSE_MS = 6L * 60 * 60 * 1000
    private const val POSTS_PER_SLOT = 2
    private const val SENT_KEPT_BYTES = 128L * 1024 * 1024
    private const val SWEEP_AGE_MS = 60L * 60 * 1000
    private val LAUNCH_SLOTS = listOf(ImageSlot.Launch, ImageSlot.Kept)
    private val RETRIED_STATUSES = setOf(404, 408, 409, 425, 429, 500, 502, 503, 504)

    fun cacheName(env: EnvironmentId, attachmentId: String): String = safe(env.value) + "_" + safe(attachmentId)

    private fun safe(text: String): String = buildString(text.length) { for (c in text) append(if (c.isLetterOrDigit() || c == '-') c else '_') }
  }
}
