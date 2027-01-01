package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId

/**
 * An image the app made ready to send: decoded, downscaled, stripped of metadata and written to [path] as
 * [mimeType]. [thumbPath] holds a small copy for previews. Both files belong to core once it takes them.
 */
data class PreparedImage(
  val path: String,
  val thumbPath: String,
  val name: String,
  val mimeType: String,
  val sizeBytes: Long,
  val width: Int,
  val height: Int,
)

/** An image on this device: in a composer, or sent from here. [id] is this device's own and never a host's. */
data class LocalImage(
  val id: String,
  val name: String,
  val mimeType: String,
  val sizeBytes: Long,
  val width: Int,
  val height: Int,
  val path: String,
  val thumbPath: String,
)

/** One picked or shared image the app makes ready only when core asks: read, downscaled and written. Null when it can never be; it throws when this device could not write it now. */
fun interface ImageSource {
  suspend fun prepare(): PreparedImage?
}

/** The image at [index] of the share [share]. The store records which of them it holds. */
internal class SharedImage(val share: String, val index: Int, val source: ImageSource) : ImageSource by source

/** What became of one pick or share. [noRoom] did not fit in the message; [notKept] found no draft to go to or could not be saved; [unusable] could not be read or breaks [ImageRules]. */
data class Intake(val added: Int, val noRoom: Int, val notKept: Int, val unusable: Int) {
  companion object {
    /** The user cleared the draft the images were for, so there is nothing to tell. */
    val CLEARED = Intake(added = 0, noRoom = 0, notKept = 0, unusable = 0)

    fun nowhere(count: Int) = Intake(added = 0, noRoom = 0, notKept = count, unusable = 0)
  }
}

/**
 * What this device knows of the images it stored for a composer. Before [Done] an empty list does not say there are none.
 * [Failed] means it stopped trying until asked again; what it stored is kept and text may go without it.
 */
enum class StoredRead { Reading, Done, Failed }

/** The images a composer or draft holds, in order, and how many more of a pick or share are still being made ready for it. */
data class HeldImages(val images: List<LocalImage>, val preparing: Int, val stored: StoredRead = StoredRead.Done) {
  /** How many more images fit beside these and those still being made ready. */
  val room: Int
    get() = (ImageRules.MAX_PER_MESSAGE - images.size - preparing).coerceAtLeast(0)

  /** Together past what a host takes in one message. Removing images resolves it. */
  val tooLarge: Boolean
    get() = !ImageRules.fitsOneMessage(images)

  companion object {
    val NONE = HeldImages(emptyList(), 0)
    val LOADING = HeldImages(emptyList(), 0, StoredRead.Reading)
  }
}

/** Where an image waits: a thread's composer, a new-thread draft, or the message that took it. */
sealed interface ImageSlot {
  data class Composer(val env: EnvironmentId, val thread: ThreadId) : ImageSlot

  data class Launch(val draft: String) : ImageSlot

  data class Sent(val env: EnvironmentId, val messageId: String) : ImageSlot
}

/**
 * One image of a message as the transcript shows it: the host's id for it and what the host says it is. A host gives an
 * upload a new id when a message takes it, so a copy this device sent is known by [sentAs], the place it had in the message
 * as sent, until that new id is recorded. Null once anything about the message leaves that place in doubt.
 */
data class ImageRef(val messageId: String, val attachmentId: String, val name: String, val mimeType: String, val sizeBytes: Long, val sentAs: Int? = null)

/** A file that shows an image. [thumbPath] is a small copy when this device made one. */
data class ImageFile(val path: String, val thumbPath: String?)

object ImageRules {
  const val LOCAL_PREFIX = "local-"
  private const val UPLOAD_PREFIX = "pending-"
  const val WIRE_TYPE = "image"
  const val MAX_BYTES = 10L * 1024 * 1024
  const val MAX_PER_MESSAGE = 100

  /** Upstream's limit on the images of one message together. */
  const val MAX_TOTAL_BYTES = 80L * 1024 * 1024
  const val MAX_TOTAL_DOCUMENT_BYTES = 100L * 1024 * 1024
  val MIME_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

  fun isLocal(id: String): Boolean = id.startsWith(LOCAL_PREFIX)

  /** Whether the host will still give the image another id: it is not uploaded yet, or no message took the upload yet. */
  fun isProvisional(id: String): Boolean = isLocal(id) || id.startsWith(UPLOAD_PREFIX)

  fun fitsOneMessage(images: List<LocalImage>): Boolean {
    if (images.size > MAX_PER_MESSAGE) return false
    var pictures = MAX_TOTAL_BYTES
    var documents = MAX_TOTAL_DOCUMENT_BYTES
    for (image in images) {
      if (image.isDocument) documents -= image.sizeBytes else pictures -= image.sizeBytes
      if (pictures < 0 || documents < 0) return false
    }
    return true
  }

  fun accepts(image: PreparedImage): Boolean = image.mimeType in MIME_TYPES && image.sizeBytes in 1..MAX_BYTES && image.name.isNotBlank()
}
