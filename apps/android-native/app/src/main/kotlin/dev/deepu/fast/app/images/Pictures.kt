package dev.deepu.fast.app.images

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Decoded images for the screen, and picked or shared images on their way into core. Thumbnails stay in memory up to
 * [memoryBytes], so scrolling back over a message shows its images on the first frame. Full-size images are decoded only for
 * the viewer and never kept.
 */
class Pictures internal constructor(
  private val core: T3Core,
  private val context: Context,
  private val firstFrame: Deferred<Unit>?,
  createPrep: () -> ImagePrep?,
  dispatcher: CoroutineDispatcher? = null,
  memoryBytes: () -> Int,
) {
  private val prep = lazy(createPrep)
  private val decoding by lazy { dispatcher ?: Dispatchers.IO.limitedParallelism(2) }
  private val telling by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
  private val cache: Lazy<LruCache<String, ImageBitmap>>

  init {
    cache = lazyCache(memoryBytes) {
      var shown = emptySet<EnvironmentId>()
      core.environments.map { list -> list.mapTo(HashSet()) { it.id } }.distinctUntilChanged().collect { live ->
        if (live.isEmpty()) trim() else (shown - live).forEach { gone -> dropHost(gone) }
        shown = live
      }
    }
  }

  constructor(
    core: T3Core,
    prep: ImagePrep?,
    context: Context,
    memoryBytes: Int,
    decoding: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(2),
  ) : this(core, context, null, { prep }, decoding, { memoryBytes })

  private fun lazyCache(memoryBytes: () -> Int, observe: suspend CoroutineScope.() -> Unit) = lazy {
    memory(memoryBytes()).also { telling.launch(block = observe) }
  }

  private fun memory(bytes: Int) = object : LruCache<String, ImageBitmap>(bytes) {
    override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().allocationByteCount
  }

  private val memory by cache
  internal val initialized get() = prep.isInitialized() || cache.isInitialized()

  @Volatile private var evictions = 0

  fun cached(key: String): ImageBitmap? = if (cache.isInitialized()) memory.get(key) else null

  /** [path] decoded to at most [edge] pixels on its long side and kept as [key]. Null when it cannot be read. */
  suspend fun thumb(key: String, path: String, edge: Int): ImageBitmap? {
    firstFrame?.await()
    memory.get(key)?.let { return it }
    val seen = evictions
    val decoded = decode(path, edge) ?: return null
    if (seen == evictions) memory.put(key, decoded)
    return decoded
  }

  fun rename(key: String, picture: ImageBitmap) {
    if (memory.get(key) == null) memory.put(key, picture)
  }

  /** [path] decoded for a full screen, not kept. */
  suspend fun full(path: String, edge: Int): ImageBitmap? {
    firstFrame?.await()
    return decode(path, edge)
  }

  suspend fun file(environment: EnvironmentId, ref: ImageRef): ImageFile? {
    firstFrame?.await()
    return core.imageFile(environment, ref)
  }

  /** The file [file] gave for [ref] could not be decoded, so the next ask fetches it again. */
  suspend fun unreadable(environment: EnvironmentId, ref: ImageRef) = core.imageUnreadable(environment, ref)

  /** Hands [uris] to [into] as one batch, made ready only as core asks, and tells the user what did not make it once it is done. */
  fun take(uris: List<Uri>, into: (List<ImageSource>) -> Deferred<Intake>) {
    if (uris.isNotEmpty()) report(into(sources(uris)))
  }

  internal suspend fun sharedSources(uris: List<Uri>, limits: AttachmentLimits = AttachmentLimits(true, AttachmentLimits.MAX_FILE_BYTES)): List<ImageSource> {
    firstFrame?.await()
    return withContext(Dispatchers.IO) {
      uris.map { uri ->
        if (runCatching { context.contentResolver.getType(uri) }.getOrNull()?.startsWith("image/") == true) photoSource(uri)
        else documentSource(context, uri, limits)
      }
    }
  }

  fun sources(uris: List<Uri>): List<ImageSource> =
    uris.map(::photoSource)

  private fun photoSource(uri: Uri) = ImageSource {
    firstFrame?.await()
    when (val result = prep.value?.prepare(uri)) {
      is ImagePrep.Result.Ready -> result.image
      ImagePrep.Result.NoSpace -> throw IOException("no space left for an image")
      ImagePrep.Result.Unusable, null -> null
    }
  }

  /** Tells the user what did not make it, once [intake] is done. */
  fun report(intake: Deferred<Intake>) {
    telling.launch {
      firstFrame?.await()
      tell(intake.await())
    }
  }

  fun tell(intake: Intake) {
    intakeWords(intake)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
  }

  fun trim() {
    evictions++
    if (cache.isInitialized()) memory.evictAll()
  }

  private fun dropHost(environment: EnvironmentId) {
    evictions++
    val prefix = hostPrefix(environment)
    for (key in memory.snapshot().keys) if (key.startsWith(prefix)) memory.remove(key)
  }

  private suspend fun decode(path: String, edge: Int): ImageBitmap? =
    withContext(decoding) {
      try {
        ImagePrep.decode(ImageDecoder.createSource(File(path)), edge, ImageDecoder.ALLOCATOR_DEFAULT).asImageBitmap()
      } catch (failure: IOException) {
        null
      } catch (failure: RuntimeException) {
        null
      }
    }
}

/** The cache key of the host's image [attachmentId] on [environment]. Forgetting a host drops every key it starts. */
fun hostImageKey(environment: EnvironmentId, attachmentId: String): String = "${hostPrefix(environment)}$attachmentId"

private fun hostPrefix(environment: EnvironmentId): String = "host/${environment.value}/"

/** What to tell the user about a pick or share, or null when every image made it. */
fun intakeWords(intake: Intake): String? {
  val full = intake.noRoom.takeIf { it > 0 }?.let { if (it == 1) "One attachment was not added: a message holds ${ImageRules.MAX_PER_MESSAGE}." else "$it attachments were not added: a message holds ${ImageRules.MAX_PER_MESSAGE}." }
  val lost = intake.notKept.takeIf { it > 0 }?.let { if (it == 1) "One attachment could not be added." else "$it attachments could not be added." }
  val unread = intake.unusable.takeIf { it > 0 }?.let { if (it == 1) "One attachment could not be read or was too large." else "$it attachments could not be read or were too large." }
  return listOfNotNull(full, lost, unread).joinToString(" ").ifEmpty { null }
}
