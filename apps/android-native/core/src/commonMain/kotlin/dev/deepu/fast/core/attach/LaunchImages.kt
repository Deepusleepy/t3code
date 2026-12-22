package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.outbox.UploadOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The images of one new-thread draft, as the launcher uses them. */
internal interface LaunchImages {
  val tray: StateFlow<HeldImages>

  /**
   * Makes [sources] ready and takes each into the draft while it is [current]. [begin] puts the draft in the store before its
   * first image, once [tray] shows them as preparing.
   */
  fun take(sources: List<ImageSource>, current: () -> Boolean, begin: suspend () -> Unit): Deferred<Intake>

  fun detach(id: String, allowed: () -> Boolean)

  /** Puts the draft images [ids] on [env]. Uploaded names them in that order. */
  suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome

  /** A launch the user took back may have reached the host, so its uploads are not used again. */
  fun reopened()

  /** Tries again to read stored images the last tries could not. */
  fun retry()

  /** Runs [commit], which moves the draft's images in the store, before anything else reads or adds one. Throws what it throws. */
  suspend fun <T> moving(commit: suspend () -> T): T

  /** Runs [commit], which removes the draft from the store, as [moving] does, then deletes its images' files. */
  suspend fun dropping(commit: suspend () -> Unit)

  /** The draft is over. Nothing here is read for it any more. */
  fun close()

  object None : LaunchImages {
    override val tray: StateFlow<HeldImages> = MutableStateFlow(HeldImages.NONE).asStateFlow()

    override fun take(sources: List<ImageSource>, current: () -> Boolean, begin: suspend () -> Unit): Deferred<Intake> = CompletableDeferred(Intake.nowhere(sources.size))

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome = UploadOutcome.Uploaded(emptyMap())

    override fun reopened() = Unit

    override fun retry() = Unit

    override suspend fun <T> moving(commit: suspend () -> T): T = commit()

    override suspend fun dropping(commit: suspend () -> Unit) = commit()

    override fun close() = Unit
  }
}
