package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.LaunchClaim
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The images of the new-thread draft, as the launcher uses them. */
internal interface LaunchImages {
  /** The draft's images; while a launch is out, the launch's. */
  val tray: StateFlow<HeldImages>

  /** Images that arrived while a launch was out, waiting for the next draft. */
  val kept: StateFlow<HeldImages>

  /** Makes [sources] ready and takes each into the draft while [open] says so at its turn, otherwise keeps it for the next draft. */
  fun take(sources: List<ImageSource>, open: () -> Boolean): Deferred<Intake>

  fun detach(id: String, allowed: () -> Boolean)

  /** Puts the draft images [ids] on [env]. Uploaded names them in that order. */
  suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome

  /**
   * A launch the host started took the draft images [ids], or when they are not known here, those uploaded as [claim]'s.
   * The draft stops showing them even before the store moves them.
   */
  suspend fun sent(claim: LaunchClaim, ids: List<String>)

  /** The store moved a started launch's images to its first message; the draft now shows what is left. */
  suspend fun claimed()

  /** The draft is open again: the kept images join it. */
  fun unkeep()

  /** A launch the user took back may have reached the host, so its uploads are not used again. */
  fun reopened()

  /** Tries again to read stored images the last tries could not. */
  fun retry()

  /** The user is clearing the draft: it shows no images from now on, and those still being made ready for it are not kept. [clear] must follow. */
  fun clearing()

  /**
   * Runs [commit], which empties the draft in the store, before anything else reads or adds an image there. False when it did
   * not succeed: the images are still the draft's and show again.
   */
  suspend fun clear(commit: suspend () -> Boolean): Boolean

  object None : LaunchImages {
    private val empty = MutableStateFlow(HeldImages.NONE).asStateFlow()

    override val tray: StateFlow<HeldImages> = empty

    override val kept: StateFlow<HeldImages> = empty

    override fun take(sources: List<ImageSource>, open: () -> Boolean): Deferred<Intake> = CompletableDeferred(Intake.nowhere(sources.size))

    override fun detach(id: String, allowed: () -> Boolean) = Unit

    override suspend fun upload(env: EnvironmentId, ids: List<String>): UploadOutcome = UploadOutcome.Uploaded(emptyMap())

    override suspend fun sent(claim: LaunchClaim, ids: List<String>) = Unit

    override suspend fun claimed() = Unit

    override fun unkeep() = Unit

    override fun reopened() = Unit

    override fun retry() = Unit

    override fun clearing() = Unit

    override suspend fun clear(commit: suspend () -> Boolean): Boolean = commit()
  }
}
