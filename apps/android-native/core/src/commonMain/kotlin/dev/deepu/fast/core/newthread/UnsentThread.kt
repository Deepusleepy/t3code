package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.Intake
import kotlinx.coroutines.Deferred

/**
 * One new thread that is not on its host's list yet, as a list shows it. A draft a screen shows is not among them until it is
 * launched. [line] is the start of its text and may be blank when it holds only images.
 */
data class UnsentThread(
  val draft: String,
  val line: String,
  val images: Int,
  val environment: EnvironmentId?,
  val host: String?,
  val project: String?,
  /** The end of the project's path that tells it from the host's other projects with the same name, when there are any. */
  val folder: String?,
  val state: UnsentState,
  /** This device could not store it as it is now. */
  val unsaved: Boolean,
  val touchedAtMs: Long,
)

sealed interface UnsentState {
  data object Draft : UnsentState

  data object Starting : UnsentState

  /** The host made the thread and its list does not show it yet. */
  data class Started(val ref: ThreadRef) : UnsentState

  /** [message] is the host's own words when it gave any. */
  data class Failed(val reason: LaunchFailure, val message: String?) : UnsentState

  /** This build cannot read what an earlier one stored. [text] is all of it that is known. It is never changed, only copied or thrown away. */
  data class Unreadable(val text: String) : UnsentState
}

/**
 * Where a share went: into [draft], [saved] once its text is on this device's storage. [images] is what became of its images,
 * also on this device when it completes. While text is not saved or an image was not kept, handing the share over again tries
 * just that again.
 */
class Shared(val draft: String, val saved: Boolean, val images: List<Deferred<Intake>>)
