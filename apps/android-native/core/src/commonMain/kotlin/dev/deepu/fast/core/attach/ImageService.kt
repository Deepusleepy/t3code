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
import dev.deepu.fast.core.persist.LaunchClaim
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
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
  /**
   * A tray in memory. [users] are the screens and batches holding it. An empty tray with none of them, nothing preparing and
   * no send in flight is [retired]; one holding images stays, so its composer shows them on the first frame when it opens
   * again. [generation] moves when the draft is cleared, so work begun for the old draft never lands in the new one.
   */
  private data class TrayState(
    val loaded: List<LocalImage>?,
    val hidden: Set<String>,
    val preparing: Int,
    val generation: Int,
    val users: Int,
    val retired: Boolean,
  ) {
    val held: HeldImages
      get() = HeldImages(loaded.orEmpty().let { all -> if (hidden.isEmpty()) all else all.filter { it.id !in hidden } }, preparing)

    val idle: Boolean
      get() = !retired && users == 0 && preparing == 0 && hidden.isEmpty() && loaded.isNullOrEmpty()
  }

  private class Tray {
    val state = MutableStateFlow(TrayState(null, emptySet(), 0, 0, 0, false))
    val held = MutableStateFlow(HeldImages.NONE)
  }

  private val trays = AtomicReference<Map<ImageSlot, Tray>>(emptyMap())
  private val writes = Mutex()
  private val fetches = AtomicReference<Map<String, Deferred<ImageFile?>>>(emptyMap())
  private val forgotten = AtomicReference<Map<EnvironmentId, Int>>(emptyMap())

  internal val traysHeld: Int
    get() = trays.load().size

  /**
   * The images [slot] shows, in order, and how many more are being made ready for it, while the answer is open. Images a send
   * took leave at once and come back if the send did not store them.
   */
  fun open(slot: ImageSlot): ImageHold {
    val tray = acquire(slot)
    if (tray.state.value.loaded == null) scope.launch { written(slot) { _, _ -> } }
    return ImageHold(tray.held.asStateFlow()) { release(slot, tray) }
  }

  /**
   * Makes [sources] ready one by one and takes each into the slot [slotOf] names at its turn, all in this service's own scope,
   * so a pick or share outlives the screen that started it. The batch takes only what fits in the slot [slotOf] names when it
   * begins, counting images still being made ready for it; that slot shows the rest as preparing until each is done. An image
   * finished after that draft was cleared or its host forgotten is not kept. Nothing is deleted without being counted in the
   * answer.
   */
  fun take(sources: List<ImageSource>, slotOf: () -> ImageSlot?): Deferred<Intake> =
    scope.async {
      var home: Tray? = null
      var homeSlot: ImageSlot? = null
      var ready = false
      var generation = 0
      var taking = 0
      locked { user ->
        val slot = slotOf() ?: return@locked
        val tray = acquire(slot)
        homeSlot = slot
        home = tray
        loaded(user, slot)
        val now = tray.state.value
        generation = now.generation
        taking = minOf(sources.size, now.held.room)
        change(tray) { it.copy(preparing = it.preparing + taking) }
        ready = true
      }
      val batch = home ?: return@async Intake.nowhere(sources.size)
      if (!ready) {
        release(homeSlot!!, batch)
        return@async Intake.nowhere(sources.size)
      }
      var added = 0
      val noRoom = sources.size - taking
      var notKept = 0
      var unusable = 0
      var left = taking
      try {
        for (source in sources.subList(0, taking)) {
          val image = prepared(source)
          locked { user ->
            if (image == null || !ImageRules.accepts(image)) {
              if (image != null) drop(image.path, image.thumbPath)
              left--
              change(batch) { it.copy(preparing = it.preparing - 1) }
              unusable++
              return@locked
            }
            val draft = batch.state.value.let { !it.retired && it.generation == generation }
            val slot = slotOf()?.takeIf { draft }
            val tray = slot?.let { loaded(user, it) }
            val local = LocalImage(ImageRules.LOCAL_PREFIX + newId(), image.name, image.mimeType, image.sizeBytes, image.width, image.height, image.path, image.thumbPath)
            val stored = tray != null && stores { user.addImage(slot, local, nowMs()) }
            left--
            if (stored && tray === batch) {
              change(batch) { it.copy(preparing = it.preparing - 1, loaded = it.loaded.orEmpty() + local) }
            } else {
              if (stored) change(tray!!) { it.copy(loaded = it.loaded.orEmpty() + local) }
              change(batch) { it.copy(preparing = it.preparing - 1) }
              if (tray != null) retire(slot, tray)
            }
            if (stored) {
              added++
            } else {
              drop(image.path, image.thumbPath)
              notKept++
            }
          }
        }
      } finally {
        if (left > 0) change(batch) { it.copy(preparing = it.preparing - left) }
        release(homeSlot!!, batch)
      }
      Intake(added, noRoom, notKept, unusable)
    }

  private inline fun stores(write: () -> Boolean): Boolean =
    try {
      write()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      false
    }

  private suspend fun prepared(source: ImageSource): PreparedImage? =
    try {
      source.prepare()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      null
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

  /** A send from a screen that holds [slot] took [ids]: they leave the composer now. */
  fun hide(slot: ImageSlot, ids: List<String>) {
    if (ids.isNotEmpty()) change(trayOf(slot)) { it.copy(hidden = it.hidden + ids) }
  }

  /** The send that took [ids] ended. The composer shows what the store holds: without them when their message took them, with them again otherwise. */
  fun settle(slot: ImageSlot, ids: List<String>) {
    if (ids.isEmpty()) return
    scope.launch { written(slot) { user, tray -> change(tray) { it.copy(loaded = user.images(slot), hidden = it.hidden - ids.toSet()) } } }
  }

  /** Forgets every composer of [env] and what was fetched from it, so pairing it again starts from the store and stray work for the old pairing adds nothing. */
  suspend fun forget(env: EnvironmentId) {
    writes.withLock {
      while (true) {
        val now = trays.load()
        val gone = now.filterKeys { it.env == env }
        if (gone.isEmpty()) break
        if (trays.compareAndSet(now, now - gone.keys)) {
          for (tray in gone.values) change(tray) { it.copy(loaded = emptyList(), hidden = emptySet(), retired = true) }
          break
        }
      }
    }
    val prefix = safe(env.value) + "_"
    while (true) {
      val now = forgotten.load()
      if (forgotten.compareAndSet(now, now + (env to (now[env] ?: 0) + 1))) break
    }
    while (true) {
      val now = fetches.load()
      if (now.keys.none { it.startsWith(prefix) } || fetches.compareAndSet(now, now.filterKeys { !it.startsWith(prefix) })) break
    }
    blobs.purge(prefix)
  }

  /** The new-thread draft's images, bound to this service. */
  val launch: LaunchImages =
    object : LaunchImages {
      override val tray: StateFlow<HeldImages> = this@ImageService.open(ImageSlot.Launch).images

      override val kept: StateFlow<HeldImages> = this@ImageService.open(ImageSlot.Kept).images

      override fun take(sources: List<ImageSource>, open: () -> Boolean): Deferred<Intake> = this@ImageService.take(sources) { if (open()) ImageSlot.Launch else ImageSlot.Kept }

      override fun detach(id: String, allowed: () -> Boolean) = this@ImageService.detach(ImageSlot.Launch, id, allowed)

      override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome =
        if (ids.isEmpty()) UploadOutcome.Uploaded(emptyMap()) else this@ImageService.upload(env, ids)

      override suspend fun sent(claim: LaunchClaim, ids: List<String>) {
        if (ids.isNotEmpty()) return hide(ImageSlot.Launch, ids)
        written(ImageSlot.Launch) { user, tray ->
          val stored = user.storedImages(tray.state.value.loaded.orEmpty().map { it.id })
          val taken = stored.values.filter { held -> held.upload?.let { it.env == claim.env && it.id in claim.uploadIds } == true }.map { it.image.id }
          if (taken.isNotEmpty()) change(tray) { it.copy(hidden = it.hidden + taken) }
        }
      }

      override suspend fun claimed() {
        written(ImageSlot.Launch) { user, tray -> change(tray) { it.copy(loaded = user.images(ImageSlot.Launch), hidden = emptySet()) } }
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
              change(loaded(user, slot)) { it.copy(loaded = emptyList(), hidden = emptySet(), generation = it.generation + 1) }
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
      currentCoroutineContext().ensureActive()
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
    val own = if (ImageRules.isLocal(ref.attachmentId)) user.image(ref.attachmentId) else user.sentImage(env, ref.messageId, ref.name, ref.mimeType, ref.sizeBytes)
    if (own != null && blobs.exists(own.path)) return ImageFile(own.path, own.thumbPath.takeIf { blobs.exists(it) })
    if (ImageRules.isLocal(ref.attachmentId)) return null
    val name = cacheName(env, ref.attachmentId)
    blobs.cached(name)?.let { return ImageFile(it, null) }
    val pairing = forgotten.load()[env]
    val mine = CompletableDeferred<ImageFile?>()
    while (true) {
      val now = fetches.load()
      now[name]?.let { return it.await() }
      if (fetches.compareAndSet(now, now + (name to mine))) break
    }
    try {
      val fetched = download(env, ref.attachmentId, name)
      if (fetched != null && forgotten.load()[env] != pairing) {
        blobs.delete(fetched.path)
        mine.complete(null)
      } else {
        mine.complete(fetched)
      }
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

  /** The file [file] gave for [ref] could not be shown. A fetched copy goes, so the next ask fetches it again. */
  suspend fun unreadable(env: EnvironmentId, ref: ImageRef) {
    if (ImageRules.isLocal(ref.attachmentId)) return
    blobs.cached(cacheName(env, ref.attachmentId))?.let { blobs.delete(it) }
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
      val held = now[slot]
      if (held != null && !held.state.value.retired) return held
      val made = Tray()
      if (trays.compareAndSet(now, now + (slot to made))) return made
    }
  }

  private fun acquire(slot: ImageSlot): Tray {
    while (true) {
      val tray = trayOf(slot)
      var taken = false
      change(tray) { now -> taken = !now.retired; if (taken) now.copy(users = now.users + 1) else now }
      if (taken) return tray
    }
  }

  private fun release(slot: ImageSlot, tray: Tray) {
    change(tray) { it.copy(users = it.users - 1) }
    retire(slot, tray)
  }

  /** Lets [tray] go once it is empty and nothing holds it. */
  private fun retire(slot: ImageSlot, tray: Tray) {
    var idle = false
    change(tray) { now -> idle = now.idle; if (idle) now.copy(retired = true) else now }
    if (!idle) return
    while (true) {
      val now = trays.load()
      if (now[slot] !== tray || trays.compareAndSet(now, now - slot)) return
    }
  }

  private suspend inline fun written(slot: ImageSlot, block: (UserStore, Tray) -> Unit) =
    locked { user ->
      val tray = loaded(user, slot)
      try {
        block(user, tray)
      } finally {
        retire(slot, tray)
      }
    }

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
      tray.held.value = state.held
      if (tray.state.value === state) return
    }
  }

  private suspend fun drop(vararg paths: String) {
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

    private val ImageSlot.env: EnvironmentId?
      get() =
        when (this) {
          is ImageSlot.Composer -> env
          is ImageSlot.Sent -> env
          ImageSlot.Launch, ImageSlot.Kept -> null
        }

    private fun safe(text: String): String = buildString(text.length) { for (c in text) append(if (c.isLetterOrDigit() || c == '-') c else '_') }
  }
}

/** A slot's images, shown while held. [close] lets the service drop them from memory when nothing else holds them. */
internal class ImageHold(val images: StateFlow<HeldImages>, private val release: () -> Unit) {
  fun close() = release()
}
