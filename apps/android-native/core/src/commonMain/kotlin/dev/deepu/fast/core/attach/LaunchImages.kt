package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.outbox.UploadOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The images of the new-thread draft, as the launcher uses them. */
internal interface LaunchImages {
  /** The draft's images; while a launch is out, the launch's. */
  val tray: StateFlow<List<LocalImage>>

  /** Images that arrived while a launch was out, waiting for the next draft. */
  val kept: StateFlow<List<LocalImage>>

  /** Takes [image] into the draft while [open] says so at its turn, otherwise keeps it for the next draft. */
  fun attach(image: PreparedImage, open: () -> Boolean)

  fun detach(id: String, allowed: () -> Boolean)

  /** Puts the draft images [ids] on [env]. Uploaded names them in that order. */
  suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome

  /** The launch that carried [uploadIds] made its thread; those images now belong to its first message. */
  suspend fun started(env: EnvironmentId, messageId: String, uploadIds: List<String>)

  /** The draft is open again: the kept images join it. */
  fun unkeep()

  /** A launch the user took back may have reached the host, so its uploads are not used again. */
  fun reopened()

  fun discarded()

  object None : LaunchImages {
    private val empty = MutableStateFlow<List<LocalImage>>(emptyList()).asStateFlow()

    override val tray: StateFlow<List<LocalImage>> = empty

    override val kept: StateFlow<List<LocalImage>> = empty

    override fun attach(image: PreparedImage, open: () -> Boolean) = Unit

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome = UploadOutcome.Uploaded(emptyMap())

    override suspend fun started(env: EnvironmentId, messageId: String, uploadIds: List<String>) = Unit

    override fun unkeep() = Unit

    override fun reopened() = Unit

    override fun discarded() = Unit
  }
}
