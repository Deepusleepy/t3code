package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.runtime.EnvironmentModel
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's one new-thread draft. Nothing throws and nothing suspends; outcomes are data in [model].
 * Every handle shows the same draft. Its first [model] is built from this device's record of the host
 * list and threads; the host's models and defaults join it once they load, and Start waits for them.
 *
 * Once the user writes, the host and project the screen shows are held: another host coming online or
 * projects reordering never moves the text. Model, access, Plan first and workspace are the user's picks
 * or else the host's current defaults. A pick the host stops offering is never swapped for another; it
 * blocks Start until the user picks again. [start] launches only what the screen drew; if anything moved
 * after that, nothing is sent and the phase says so.
 *
 * [start] launches the thread with ids the draft minted once. From the moment a launch may have left
 * the device until the host answers, the draft is [NewThreadModel.locked]: picks and [edit] change
 * nothing, and [start] sends the same launch again to the same host, which recognizes it, so a lost
 * reply never makes two threads. [editAgain] unlocks it with new ids for a different launch. The
 * launch is stored on this device before it is sent; when that fails nothing is sent.
 */
interface NewThreadHandle {
  val model: StateFlow<NewThreadModel>

  /**
   * Makes [images] ready and takes them into the draft as one batch that outlives this handle. While a launch is out or locked
   * they are kept for the next draft, as shared text is. What does not fit is never made ready and counts as not added.
   */
  fun attach(images: List<ImageSource>): Deferred<Intake>

  fun detach(id: String)

  /** Tries again to read the draft's stored images after [NewThreadModel.imagesUnread] said that failed. */
  fun retryImages()

  fun pickHost(environment: EnvironmentId)

  fun pickProject(pick: ProjectPick)

  fun pickModel(pick: ModelPick)

  fun pickRuntime(mode: RuntimeMode)

  fun pickPlan(on: Boolean)

  fun pickWorkspace(mode: WorkspaceMode)

  /** The field's text, saved as the draft. */
  fun edit(text: String)

  /** Adds text another app shared after the draft's text. While a launch is locked or starting it is kept in [NewThreadModel.kept] instead and never sent with it. */
  fun receive(shared: String)

  /**
   * The Start tap. [seen] is the model the screen drew and [text] the field's text, read together at the tap. [text] becomes
   * the draft's text; the launch goes out only while [seen] can start and shows exactly where it would go. A tap while the draft's
   * images are still being read waits for them: it starts exactly this when there are none the screen had not shown, and
   * otherwise, or when the draft changes first, starts nothing and [NewThreadModel.phase] says why. Closing this handle drops it.
   */
  fun start(seen: NewThreadModel, text: String)

  /** Leaves a locked launch behind: new ids, the same text and picks, editable again. A thread the earlier launch made on the host stays there. */
  fun editAgain()

  /**
   * Throws the text and images away and starts over with new ids. Picks stay. Nothing happens while starting. The draft is gone
   * once the store took that; when it cannot, the draft stays whole and fails as [LaunchFailure.NotCleared].
   */
  fun discard()

  /** Idempotent. After it every method is a no-op. */
  fun close()
}

/** Two pieces of text the user wrote or shared, one after the other, as a new-thread draft holds them. */
fun joinWritten(first: String, second: String): String =
  when {
    second.isEmpty() -> first
    first.isBlank() -> second
    else -> first.trimEnd() + "\n\n" + second
  }

data class NewThreadModel(
  val hosts: List<EnvironmentModel>,
  val host: EnvironmentId?,
  /** Most recently active first. */
  val projects: List<ProjectChoice>,
  val project: ProjectPick?,
  /** What the host said it offers, from this device's last record of it. Unusable ones carry the host's reason. */
  val providers: List<ProviderFacts>,
  val model: ModelPick?,
  val runtimes: List<RuntimeMode>,
  val runtime: RuntimeMode,
  val canPlan: Boolean,
  val plan: Boolean,
  val workspaces: List<WorkspaceMode>,
  val workspace: WorkspaceMode,
  /** Whether [workspace] is final. While the project's t3.json decides it and is still reading or could not be read, Start waits for it or a pick. */
  val workspaceDefault: WorkspaceDefault,
  /** The stored draft text. A field takes it when it opens; it does not need to follow it after. */
  val text: String,
  /** The draft's images in the order they go; while locked, the launch's. */
  val images: List<LocalImage>,
  /** How many more images of a pick or share are being made ready for the draft. Start waits for them. */
  val preparing: Int,
  /** Whether the picked host takes images. */
  val takesImages: Boolean,
  /** This device could not read what images it stored for the draft. They are kept, Start goes without them, and [NewThreadHandle.retryImages] tries again. */
  val imagesUnread: Boolean,
  /** Text that arrived while the launch is locked or starting. It becomes the next draft's text, or joins [text] on [NewThreadHandle.editAgain]. */
  val kept: String,
  /** How many images arrived while the launch is locked or starting. They join the next draft as [kept] does. */
  val keptImages: Int,
  val locked: Boolean,
  val phase: LaunchPhase,
  /** Why [start] would do nothing right now. Empty when it would launch. */
  val blockers: Set<StartBlocker>,
  /** False while the providers are this device's record and the host has not confirmed them in this run. */
  val factsLive: Boolean,
) {
  val canStart: Boolean
    get() = blockers.isEmpty() && !phase.holdsDraft

  /** The workspace to show as picked: none while [workspaceDefault] is not settled, since [workspace] is only a stand-in then. */
  val settledWorkspace: WorkspaceMode?
    get() = workspace.takeIf { workspaceDefault == WorkspaceDefault.Settled }
}

data class ProjectChoice(val pick: ProjectPick, val title: String, val path: String?, val isScratch: Boolean = false)

sealed interface ProjectPick {
  data class Existing(val id: ProjectId) : ProjectPick

  /** The host's scratch project: a folder of its own, made on first use. */
  data object Scratch : ProjectPick
}

data class ModelPick(val instanceId: String, val model: String)

enum class WorkspaceMode { Local, NewWorktree }

enum class WorkspaceDefault { Settled, Reading, Unreadable }

enum class StartBlocker {
  NoHost, HostOffline, NeedsPairing, NoProject, NoModel, RuntimeUnsupported, PlanUnsupported, WorkspaceUnsupported,

  /** The project's t3.json names the workspace and is still being read. A workspace the user picks starts at once. */
  WorkspaceDefaultReading,

  /** The project's t3.json names the workspace and could not be read. A workspace the user picks starts. */
  WorkspaceDefaultUnreadable,

  /** The draft holds images and the host does not take uploads. */
  ImagesUnsupported,

  /** Images of a pick or share are still being made ready for the draft. */
  ImagesPreparing,

  /** The draft's images are being read from this device's storage. */
  ImagesLoading,

  /** The draft's images together are past what a host takes in one message. */
  ImagesTooLarge,

  /** The draft holds more images than one message takes, after images kept during a launch joined it. */
  TooManyImages,

  /** Neither text nor an image. */
  EmptyMessage,
}

sealed interface LaunchPhase {
  data object Editing : LaunchPhase

  data object Starting : LaunchPhase

  /** The draft is being cleared on this device. Until that ends it is still the draft. */
  data object Clearing : LaunchPhase

  /** The host made the thread with the first message. The draft is already a fresh one. */
  data class Started(val ref: ThreadRef) : LaunchPhase

  /** [message] is the host's own words when it gave any. */
  data class Failed(val reason: LaunchFailure, val message: String?) : LaunchPhase
}

/** Whether the draft waits for this phase to end before anything can change it. */
val LaunchPhase.holdsDraft: Boolean
  get() = this == LaunchPhase.Starting || this == LaunchPhase.Clearing

enum class LaunchFailure {
  /** Nothing left this device. */
  Offline,

  /** The host, project or another choice changed after the screen showed it. Nothing was sent. */
  Changed,

  /** This device could not store the launch before sending it, so nothing was sent. */
  NotSaved,

  /** This device could not clear the stored draft, so all of it is still there. */
  NotCleared,

  /** Start was tapped while the draft's images were being read, and there are some the screen had not shown. Nothing was sent. */
  ImagesFound,

  /** Start was tapped while the draft's images were being read, and they could not be. Nothing was sent. */
  ImagesUnread,

  /** This device's grant may not start threads. */
  NotPermitted,

  /** The host answered no. It may have made part of the thread; trying again finishes or repeats the same launch. */
  Refused,

  /** It left and no answer came, or the app stopped while it was out. Trying again sends the same launch. */
  Unconfirmed,

  /** The host answered with something this build cannot read. It may have made the thread. */
  Unreadable,

  /** An image could not go to the host as it is. Nothing was sent. */
  ImageRefused,

  /** The images could not be put on the host yet. Nothing was sent; trying again uploads them again. */
  ImagesNotUploaded,
}
