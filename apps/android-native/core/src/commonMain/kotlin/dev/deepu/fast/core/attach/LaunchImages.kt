package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.outbox.UploadOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The images of the new-thread draft, as the launcher uses them. */
internal interface LaunchImages {
  val tray: StateFlow<List<LocalImage>>

  fun attach(image: PreparedImage, allowed: () -> Boolean)

  fun detach(id: String, allowed: () -> Boolean)

  /** Puts every draft image on [env]. Uploaded names them in the draft's order. */
  suspend fun upload(env: EnvironmentId): UploadOutcome

  /** The launch that carried [uploadIds] made its thread; those images now belong to its first message. */
  suspend fun started(env: EnvironmentId, messageId: String, uploadIds: List<String>)

  /** A launch the user took back may have reached the host, so its uploads are not used again. */
  fun reopened()

  fun discarded()

  object None : LaunchImages {
    override val tray: StateFlow<List<LocalImage>> = MutableStateFlow<List<LocalImage>>(emptyList()).asStateFlow()

    override fun attach(image: PreparedImage, allowed: () -> Boolean) = Unit

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId): UploadOutcome = UploadOutcome.Uploaded(emptyMap())

    override suspend fun started(env: EnvironmentId, messageId: String, uploadIds: List<String>) = Unit

    override fun reopened() = Unit

    override fun discarded() = Unit
  }
}
