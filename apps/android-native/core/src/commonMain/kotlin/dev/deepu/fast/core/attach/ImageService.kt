package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.SessionPort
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
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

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
  private val attachmentLimitsOf: (EnvironmentId) -> AttachmentLimits? = { null },
  private val conserveData: () -> Boolean = { false },
) {
  private data class TrayState(
    val loaded: List<LocalImage>?,
    val hidden: Set<String>,
    val preparing: Int,
    val screens: Int,
    val reading: Boolean,
    val failed: Boolean,
    val retired: Boolean,
  ) {
    val held: HeldImages
      get() =
        HeldImages(
          loaded.orEmpty().let { all -> if (hidden.isEmpty()) all else all.filter { it.id !in hidden } },
          preparing,
          if (loaded != null) StoredRead.Done else if (failed) StoredRead.Failed else StoredRead.Reading,
        )

    val idle: Boolean
      get() = !retired && screens == 0 && preparing == 0 && hidden.isEmpty() && loaded.isNullOrEmpty()
  }

  private class Tray(val slot: ImageSlot) {
    val state = MutableStateFlow(TrayState(null, emptySet(), 0, 0, reading = false, failed = false, retired = false))
    val held = MutableStateFlow(HeldImages.LOADING)
  }

  /** A fetch of one image for one pairing of its host: [pairing] counts how often the host was forgotten before it began. */
  private data class FetchKey(val name: String, val pairing: Int)

  private val trays = AtomicReference<Map<ImageSlot, Tray>>(emptyMap())
  private val writes = Mutex()
  private val publishing = Mutex()
  private val downloadLimit = Semaphore(MAX_CONCURRENT_DOWNLOADS)
  private val slowDownloadLimit = Semaphore(1)
  private val fetches = AtomicReference<Map<FetchKey, CompletableDeferred<ImageFile?>>>(emptyMap())
  private val forgotten = AtomicReference<Map<EnvironmentId, Int>>(emptyMap())

  internal val traysHeld: Int
    get() = trays.load().size

  /**
   * The images [slot] shows, in order, and how many more are being made ready for it, while the answer is open. Images a send
   * took leave at once and come back if the send did not store them.
   */
  fun open(slot: ImageSlot): ImageHold {
    val tray = hold({ trayOf(slot) }) { it.copy(screens = it.screens + 1) }
    read(tray)
    return ImageHold(tray.held.asStateFlow(), { read(tray) }) {
      change(tray) { it.copy(screens = it.screens - 1) }
      retire(tray)
    }
  }

  /** Reads what the store holds for [tray] unless that is known, on its way, or for no screen. */
  private fun read(tray: Tray) {
    var begins = false
    change(tray) { now ->
      begins = now.loaded == null && now.screens > 0 && !now.reading && !now.retired
      if (begins) now.copy(reading = true, failed = false) else now
    }
    if (begins) scope.launch { load(tray) }
  }

  private suspend fun load(tray: Tray) {
    var failure: Exception? = null
    try {
      for (wait in READ_WAITS_MS) {
        delay(wait)
        if (!reading(tray)) return
        try {
          writes.withLock { store()?.images(tray.slot)?.let { stored -> change(tray) { if (it.loaded == null) it.copy(loaded = stored) else it } } }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (thrown: Exception) {
          if (failure == null) failure = thrown
        }
        if (!reading(tray)) return
      }
      change(tray) { it.copy(reading = false, failed = it.loaded == null) }
    } finally {
      failure?.let(onError)
    }
  }

  /** Whether the read of [tray] still has work and someone to do it for. Ends it when not. */
  private fun reading(tray: Tray): Boolean {
    var goes = false
    change(tray) { now ->
      goes = now.loaded == null && now.screens > 0 && !now.retired
      if (goes) now else now.copy(reading = false)
    }
    return goes
  }

  /**
   * Makes [sources] ready one by one and takes each into the slot [slotOf] names at its turn, all in this service's own scope,
   * so a pick or share outlives the screen that started it. The batch takes only what fits in the slot [slotOf] names when it
   * begins, counting images still being made ready for it; that slot shows the rest as preparing until each is done, and
   * [begin] runs before the first is. Once [current] is false the draft they were for is gone: the rest are not kept and
   * nothing is told. Otherwise nothing is deleted without being counted in the answer.
   */
  fun take(sources: List<ImageSource>, current: () -> Boolean = { true }, begin: suspend () -> Unit = {}, slotOf: () -> ImageSlot?): Deferred<Intake> =
    scope.async {
      var home: Tray? = null
      var taking = 0
      locked { user ->
        val slot = slotOf() ?: return@locked
        home =
          hold({ loaded(user, slot) }) { now ->
            taking = if (current()) minOf(sources.size, now.held.room) else 0
            now.copy(preparing = now.preparing + taking)
          }
      }
      val batch = home ?: return@async if (current()) Intake.nowhere(sources.size) else Intake.CLEARED
      var added = 0
      var notKept = 0
      var unusable = 0
      var left = taking
      try {
        begin()
        for (source in sources.subList(0, taking)) {
          if (!current() || batch.state.value.retired) break
          var failed = false
          val image = prepared(source) { failed = true }
          left--
          val document = ((source as? SharedImage)?.source ?: source) as? DocumentSource
          if (image != null && (ImageRules.accepts(image) || document != null &&
              image.width == 0 && image.height == 0 && document.limits.acceptsFile(image.name, image.mimeType, image.sizeBytes))) {
            when (keep(image, source as? SharedImage, batch, current, slotOf)) {
              Kept.Yes -> {
                added++
                continue
              }
              Kept.Full -> if (source is SharedImage) unusable++ else notKept++
              Kept.No -> notKept++
            }
          } else {
            if (failed) notKept++ else unusable++
            change(batch) { it.prepared(1, current) }
          }
          if (image != null) drop(image.path, image.thumbPath)
        }
      } finally {
        change(batch) { it.prepared(left, current) }
        retire(batch)
      }
      if (current()) Intake(added, sources.size - taking, notKept + left, unusable) else Intake.CLEARED
    }

  /** Clearing a draft already took what it was preparing off its count, so only a [current] batch takes its own off. */
  private fun TrayState.prepared(count: Int, current: () -> Boolean): TrayState = if (current()) copy(preparing = (preparing - count).coerceAtLeast(0)) else this

  /** Puts [image] in the draft it is for now and stores it, so a clear or forget at any point also takes it. False when it is not kept. */
  private enum class Kept { Yes, Full, No }

  private suspend fun keep(image: PreparedImage, shared: SharedImage?, batch: Tray, current: () -> Boolean, slotOf: () -> ImageSlot?): Kept {
    val local = LocalImage(ImageRules.LOCAL_PREFIX + newId(), image.name, image.mimeType, image.sizeBytes, image.width, image.height, image.path, image.thumbPath)
    var waiting = true
    var stored = Kept.No
    locked { user ->
      val slot = slotOf() ?: return@locked
      if (local.isDocument && !ImageRules.fitsOneMessage(user.images(slot) + local)) {
        stored = Kept.Full
        return@locked
      }
      val tray = if (slot == batch.slot) batch else trayOf(slot)
      var shown = false
      change(tray) { now ->
        shown = current() && !now.retired
        if (shown) now.copy(loaded = now.loaded?.plus(local), preparing = if (tray === batch) (now.preparing - 1).coerceAtLeast(0) else now.preparing) else now
      }
      if (!shown) return@locked
      if (tray === batch) waiting = false
      try {
        if (user.addImage(slot, local, nowMs(), shared)) stored = Kept.Yes
      } finally {
        if (stored != Kept.Yes) change(tray) { it.copy(loaded = it.loaded?.minus(local)) }
      }
    }
    if (waiting) change(batch) { it.prepared(1, current) }
    return stored
  }

  private suspend inline fun prepared(source: ImageSource, onFailed: () -> Unit): PreparedImage? =
    try {
      source.prepare()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      onFailed()
      null
    }

  fun detach(slot: ImageSlot, id: String, allowed: () -> Boolean = { true }) {
    scope.launch {
      locked { user ->
        val tray = trays.load()[slot] ?: return@locked
        val image = tray.state.value.loaded?.firstOrNull { it.id == id } ?: return@locked
        if (!allowed() || !user.removeImage(slot, id)) return@locked
        change(tray) { it.copy(loaded = it.loaded?.minus(image)) }
        retire(tray)
        drop(image.path, image.thumbPath)
      }
    }
  }

  /** A send from a screen that holds [slot] took [ids]: they leave the composer now. */
  fun hide(slot: ImageSlot, ids: List<String>) {
    if (ids.isNotEmpty()) hold({ trayOf(slot) }) { it.copy(hidden = it.hidden + ids) }
  }

  /** The send that took [ids] ended. The composer shows what the store holds: without them when their message took them, with them again otherwise. */
  fun settle(slot: ImageSlot, ids: List<String>) {
    if (ids.isNotEmpty()) scope.launch { reread(slot) { it.copy(hidden = it.hidden - ids.toSet()) } }
  }

  /** Shows [slot] as the store holds it now, after [settled]. When that cannot be read it is unread again, so nothing stays hidden or shown on a guess. */
  private suspend fun reread(slot: ImageSlot, settled: (TrayState) -> TrayState = { it }) {
    val tray = trays.load()[slot] ?: return
    var known = false
    locked { user ->
      val stored = user.images(slot)
      change(tray) { settled(it).copy(loaded = stored) }
      known = true
    }
    if (!known) change(tray) { settled(it).copy(loaded = null) }
    read(tray)
    retire(tray)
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
    publishing.withLock {
      while (true) {
        val now = forgotten.load()
        if (forgotten.compareAndSet(now, now + (env to (now[env] ?: 0) + 1))) break
      }
      blobs.purge(safe(env.value) + "_")
    }
  }

  private fun pairingOf(env: EnvironmentId): Int = forgotten.load()[env] ?: 0

  /** The images of the new-thread draft [draft], read from the first call on until they are closed. */
  fun launch(draft: String): LaunchImages =
    object : LaunchImages {
      private val slot = ImageSlot.Launch(draft)
      private val hold = this@ImageService.open(slot)

      override val tray: StateFlow<HeldImages> = hold.images

      override fun take(sources: List<ImageSource>, current: () -> Boolean, begin: suspend () -> Unit): Deferred<Intake> = this@ImageService.take(sources, current, begin) { slot }

      override fun detach(id: String, allowed: () -> Boolean) = this@ImageService.detach(slot, id, allowed)

      override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome =
        if (ids.isEmpty()) UploadOutcome.Uploaded(emptyMap()) else this@ImageService.upload(env, ids)

      override fun reopened() {
        scope.launch { locked { user -> user.clearUploads(slot) } }
      }

      override fun retry() = hold.retry()

      override suspend fun <T> moving(commit: suspend () -> T): T = writes.withLock { commit() }

      override suspend fun dropping(commit: suspend () -> Unit) =
        writes.withLock {
          val held = store()?.images(slot).orEmpty()
          commit()
          trays.load()[slot]?.let { tray -> change(tray) { it.copy(loaded = emptyList()) } }
          for (image in held) drop(image.path, image.thumbPath)
        }

      override fun close() = hold.close()
    }

  fun uploader(env: EnvironmentId): Uploader = Uploader { _, ids -> upload(env, ids) }

  /** Puts [ids] on [env], reusing what an earlier upload left there. */
  suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome {
    val user = store() ?: return UploadOutcome.Later
    val stored = user.storedImages(ids)
    if (ids.isEmpty()) return UploadOutcome.Uploaded(emptyMap())
    val lane = port(env) ?: return UploadOutcome.Later
    val session = lane.sessions.value ?: return UploadOutcome.Later
    val hasDocuments = stored.values.any { it.image.isDocument }
    val fromFacts = attachmentLimitsOf(env)?.takeIf { !hasDocuments || !it.images || it.fileBytes != null }
    val limits = fromFacts ?: when (val config = lane.callOn(session, attachmentConfig, Unit)) {
      is Outcome.Ok -> config.value
      Outcome.Offline, Outcome.Unconfirmed -> return UploadOutcome.Later
      else -> return UploadOutcome.Refused(NOT_PERMITTED)
    }
    if (!limits.images) return UploadOutcome.Refused(NOT_PERMITTED)
    for (held in stored.values) {
      val file = held.image
      if (file.isDocument && !limits.acceptsFile(file.name, file.mimeType, file.sizeBytes)) return UploadOutcome.Refused("FileAttachmentUnsupported")
    }
    val refs = LinkedHashMap<String, AttachmentRef>(ids.size)
    for (id in ids) {
      currentCoroutineContext().ensureActive()
      val held = stored[id] ?: return UploadOutcome.Refused(IMAGE_MISSING)
      val image = held.image
      val kept = held.upload?.takeIf { it.env == env && nowMs() - it.atMs in 0 until REUSE_MS }?.id
      val hostId = kept ?: when (val sent = send(env, image, user, session)) {
        is Sent.Done -> sent.id
        is Sent.Stopped -> return sent.outcome
      }
      refs[id] = AttachmentRef(if (image.isDocument) "file" else ImageRules.WIRE_TYPE, hostId, image.name, image.mimeType, image.sizeBytes)
    }
    return UploadOutcome.Uploaded(refs)
  }

  private sealed interface Sent {
    class Done(val id: String) : Sent

    class Stopped(val outcome: UploadOutcome) : Sent
  }

  private suspend fun send(env: EnvironmentId, image: LocalImage, user: UserStore, session: SessionPort): Sent {
    if (!blobs.exists(image.path)) return Sent.Stopped(UploadOutcome.Refused(IMAGE_MISSING))
    val lane = port(env) ?: return Sent.Stopped(UploadOutcome.Later)
    val minted = if (image.isDocument) lane.callOn(session, fileUploadSlot, image)
      else lane.callOn(session, PlainRpcs.createUploadSlot, UploadSlotQuery(image.name, image.mimeType, image.sizeBytes))
    val slot =
      when (minted) {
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
   * download. Null when none can be had now, or [env] was forgotten meanwhile; asking again tries again. Concurrent asks for
   * one image share one download.
   */
  suspend fun file(env: EnvironmentId, ref: ImageRef): ImageFile? {
    val pairing = pairingOf(env)
    return found(env, ref, pairing)?.takeIf { pairingOf(env) == pairing }
  }

  suspend fun cachedFile(env: EnvironmentId, ref: ImageRef): ImageFile? {
    val pairing = pairingOf(env)
    val user = store() ?: return null
    val own = if (ImageRules.isLocal(ref.attachmentId)) user.image(ref.attachmentId) else user.sentImage(env, ref)
    if (own != null && blobs.exists(own.path)) return ImageFile(own.path, own.thumbPath.takeIf { blobs.exists(it) }).takeIf { pairingOf(env) == pairing }
    if (ImageRules.isLocal(ref.attachmentId)) return null
    val name = nameOf(user, env, ref) ?: return null
    return publishing.withLock { blobs.cached(name) }?.let { ImageFile(it, null) }?.takeIf { pairingOf(env) == pairing }
  }

  private suspend fun found(env: EnvironmentId, ref: ImageRef, pairing: Int): ImageFile? {
    val user = store() ?: return null
    val own = if (ImageRules.isLocal(ref.attachmentId)) user.image(ref.attachmentId) else user.sentImage(env, ref)
    if (own != null && blobs.exists(own.path)) return ImageFile(own.path, own.thumbPath.takeIf { blobs.exists(it) })
    if (ImageRules.isLocal(ref.attachmentId)) return null
    val name = nameOf(user, env, ref) ?: return null
    publishing.withLock { blobs.cached(name) }?.let { return ImageFile(it, null) }
    val key = FetchKey(name, pairing)
    val mine = CompletableDeferred<ImageFile?>()
    while (true) {
      val now = fetches.load()
      now[key]?.let { return it.await() }
      if (fetches.compareAndSet(now, now + (key to mine))) break
    }
    var file: ImageFile? = null
    try {
      file = download(env, ref)?.let { publish(it, env, key) }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    } finally {
      while (true) {
        val now = fetches.load()
        if (fetches.compareAndSet(now, now - key)) break
      }
      mine.complete(file)
    }
    return file
  }

  /** Lets others find the finished download at [path], unless [env] was forgotten since it was asked for. Then it is deleted, even when nobody waits any more. */
  private suspend fun publish(path: String, env: EnvironmentId, key: FetchKey): ImageFile? =
    withContext(NonCancellable) {
      publishing.withLock {
        if (pairingOf(env) == key.pairing) {
          blobs.keep(path, key.name)?.let { ImageFile(it, null) }
        } else {
          blobs.delete(path)
          null
        }
      }
    }

  /** The file [file] gave for [ref] could not be shown. A copy the host can replace goes, so the next ask fetches it. */
  suspend fun unreadable(env: EnvironmentId, ref: ImageRef) {
    if (ImageRules.isLocal(ref.attachmentId)) return
    locked { user -> user.dropSentImage(env, ref)?.let { drop(it.path, it.thumbPath) } }
    val name = store()?.let { nameOf(it, env, ref) } ?: return
    publishing.withLock { blobs.cached(name)?.let { blobs.delete(it) } }
  }

  private suspend fun nameOf(user: UserStore, env: EnvironmentId, ref: ImageRef): String? = user.registration(env)?.let { cacheName(env, it.addedAtMs, ref.attachmentId) }

  private suspend fun download(env: EnvironmentId, ref: ImageRef): String? {
    val limit = if (ref.mimeType in ImageRules.MIME_TYPES) ImageRules.MAX_BYTES * 2 else AttachmentLimits.MAX_FILE_BYTES
    if (ref.sizeBytes > limit) return null
    val gate = if (conserveData()) slowDownloadLimit else downloadLimit
    return gate.withPermit {
      val lane = port(env) ?: return@withPermit null
      val asset = lane.call(PlainRpcs.attachmentUrl, AttachmentUrlQuery(AttachmentResource(ATTACHMENT, ref.attachmentId))) as? Outcome.Ok ?: return@withPermit null
      val base = origin(env) ?: return@withPermit null
      try {
        blobs.download(base + asset.value.relativeUrl, limit)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        null
      }
    }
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
      val made = Tray(slot)
      if (trays.compareAndSet(now, now + (slot to made))) return made
    }
  }

  private inline fun hold(find: () -> Tray, block: (TrayState) -> TrayState): Tray {
    while (true) {
      val tray = find()
      var alive = false
      change(tray) { now -> alive = !now.retired; if (alive) block(now) else now }
      if (alive) return tray
    }
  }

  private fun retire(tray: Tray) {
    var idle = false
    change(tray) { now -> idle = now.idle; if (idle) now.copy(retired = true) else now }
    if (!idle) return
    while (true) {
      val now = trays.load()
      if (now[tray.slot] !== tray || trays.compareAndSet(now, now - tray.slot)) return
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
    private const val MAX_CONCURRENT_DOWNLOADS = 3

    /** The host deletes an upload no message claimed a day after it arrived. Reusing one only within a quarter of that keeps a send from naming a deleted upload. */
    const val REUSE_MS = 6L * 60 * 60 * 1000
    private const val POSTS_PER_SLOT = 2

    /** How long to wait before each try to read a composer's images. Storage that stays busy past the last one is not asked again until the user is. */
    private val READ_WAITS_MS = longArrayOf(0, 250, 500, 1_000)
    private const val SENT_KEPT_BYTES = 128L * 1024 * 1024
    private const val SWEEP_AGE_MS = 60L * 60 * 1000
    private val RETRIED_STATUSES = setOf(404, 408, 409, 425, 429, 500, 502, 503, 504)

    fun cacheName(env: EnvironmentId, addedAtMs: Long, attachmentId: String): String = fetchedPrefix(env, addedAtMs) + safe(attachmentId)

    /** How the name of every download from [env] starts, until it is forgotten: added again, it starts anew and never shares a file with what was left. */
    fun fetchedPrefix(env: EnvironmentId, addedAtMs: Long): String = safe(env.value) + "_" + addedAtMs + "_"

    private val ImageSlot.env: EnvironmentId?
      get() =
        when (this) {
          is ImageSlot.Composer -> env
          is ImageSlot.Sent -> env
          is ImageSlot.Launch -> null
        }

    fun safe(text: String): String = buildString(text.length) { for (c in text) append(if (c.isLetterOrDigit() || c == '-') c else '_') }
  }
}

/** A slot's images, shown while held. [close] lets the service drop them from memory when nothing else holds them. */
@OptIn(ExperimentalAtomicApi::class)
internal class ImageHold(val images: StateFlow<HeldImages>, val retry: () -> Unit, private val release: () -> Unit) {
  private val open = AtomicBoolean(true)

  fun close() {
    if (open.exchange(false)) release()
  }
}
