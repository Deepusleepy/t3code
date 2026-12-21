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

/** Where an image waits: a thread's composer, the new-thread draft, images kept for the next draft, or the message that took it. */
sealed interface ImageSlot {
  data class Composer(val env: EnvironmentId, val thread: ThreadId) : ImageSlot

  data object Launch : ImageSlot

  /** Images that arrived while a new-thread launch was out. They join the draft once it is open again. */
  data object Kept : ImageSlot

  data class Sent(val env: EnvironmentId, val messageId: String) : ImageSlot
}

/** One image of a message as the transcript shows it: its place in the message and the host's id for it. */
data class ImageRef(val messageId: String, val index: Int, val attachmentId: String)

/** A file that shows an image. [thumbPath] is a small copy when this device made one. */
data class ImageFile(val path: String, val thumbPath: String?)

object ImageRules {
  const val LOCAL_PREFIX = "local-"
  const val WIRE_TYPE = "image"
  const val MAX_BYTES = 10L * 1024 * 1024
  const val MAX_PER_MESSAGE = 10
  val MIME_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

  fun isLocal(id: String): Boolean = id.startsWith(LOCAL_PREFIX)

  fun accepts(image: PreparedImage): Boolean = image.mimeType in MIME_TYPES && image.sizeBytes in 1..MAX_BYTES && image.name.isNotBlank()
}
