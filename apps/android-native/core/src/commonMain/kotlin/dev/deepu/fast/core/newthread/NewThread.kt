package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.runtime.EnvironmentModel
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

/**
 * One new thread as a screen writes it. Nothing throws and nothing suspends; outcomes are data in [model]. Its first [model] is
 * built from this device's record of the host list and threads; the host's models and defaults join it once they load, and
 * Start waits for them.
 *
 * A draft is open in one place. Opening it again somewhere else ends this handle: [NewThreadModel.elsewhere] says so and every
 * method is a no-op from then on.
 *
 * A new worktree starts from the branch the user picked, or else from the one the official apps take: the repository's default
 * branch, or the current one when it names none. The host lists its branches when the draft opens, and Start waits for that.
 *
 * Once the draft holds text or an image, the host and project the screen shows are held: another host coming online or
 * projects reordering never moves it, and a host or project that goes away leaves it waiting for a pick. Model, access, Plan
 * first and workspace are the user's picks or else the host's current defaults. A pick the host stops offering is never
 * swapped for another; it blocks Start until the user picks again. [start] launches only what the screen drew; if anything
 * moved after that, nothing is sent and the phase says so.
 *
 * [start] launches the thread with ids the draft minted once, and goes on after this handle closes. From the moment a launch
 * may have left the device until the host proves it made nothing, the draft is [NewThreadModel.locked]: picks and [edit] change
 * nothing, and [start] sends the same launch again to the same host, which recognizes it, so a lost reply or an error after the
 * thread was made never makes two threads.
 * [editAgain] unlocks it with new ids for a different launch. The launch is stored on this device before it is sent; when that
 * fails nothing is sent.
 */
interface NewThreadHandle {
  /** Names this draft for as long as it exists, also after the app restarts. */
  val draft: String

  val model: StateFlow<NewThreadModel>

  /** Makes [images] ready and takes them into the draft as one batch that outlives this handle. What does not fit is never made ready and counts as not added. */
  fun attach(images: List<ImageSource>): Deferred<Intake>

  fun detach(id: String)

  /** Tries again to read the draft's stored images after [NewThreadModel.imagesUnread] said that failed. */
  fun retryImages()

  /** Tries to store the draft again after [NewThreadModel.unsaved] said that failed. */
  fun saveAgain()

  fun pickHost(environment: EnvironmentId, remember: Boolean = true)

  fun pickProject(pick: ProjectPick, remember: Boolean = true)

  fun pickModel(pick: ModelPick, remember: Boolean = true)

  fun pickRuntime(mode: RuntimeMode)

  fun pickPlan(on: Boolean)

  fun pickWorkspace(mode: WorkspaceMode)

  /** Starts the new worktree from the branch [name]. */
  fun pickBase(name: String)

  /** The project's branches whose name matches [query], or null when the host could not say. Cancelling it gives the question up. */
  fun findBranches(query: String): Deferred<List<Branch>?>

  /** The field's text, saved as the draft. */
  fun edit(text: String)

  /** Gives [NewThreadModel.arrived] to the field, once, and makes it part of the draft's text. The field shows it after its own text. */
  fun takeArrived(): String

  /**
   * The Start tap. [seen] is the model the screen drew and [text] the field's text, read together at the tap. [text] becomes
   * the draft's text; the launch goes out only while [seen] can start and shows exactly where it would go. A tap while the draft's
   * images are still being read waits for them: it starts exactly this when there are none the screen had not shown, and
   * otherwise, or when the draft changes first, starts nothing and [NewThreadModel.phase] says why. Closing this handle drops it.
   */
  fun start(seen: NewThreadModel, text: String)

  /** Leaves a locked launch behind: new ids, the same text and picks, editable again. A thread the earlier launch made on the host stays there. */
  fun editAgain()

  /** The screen is gone and may come back, as when the system rebuilds it: the draft stays exactly as it is. Idempotent. After it every method is a no-op. */
  fun close()

  /** [close], once the user left the draft: one that never got text or an image goes, with what was picked for it. */
  fun leave()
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
  /** The branch a new worktree starts from. Null while [workspace] is not one, or while none is known; [blockers] says why. */
  val base: String?,
  /** Whether the worktree starts from the remote's newest state of [base]. */
  val baseFromRemote: Boolean,
  /** The branches to offer, [base] among them, the current and the default one first. [NewThreadHandle.findBranches] finds others when [hasMoreBranches]. */
  val branches: List<Branch>,
  val hasMoreBranches: Boolean,
  /** The draft's text. A field takes it when it opens; after that only [arrived] adds to it. */
  val text: String,
  /** Text another app shared while the field was open, already stored after [text]. [NewThreadHandle.takeArrived] hands it to the field. */
  val arrived: String,
  /** The draft's images in the order they go; while locked, the launch's. */
  val images: List<LocalImage>,
  /** How many more images of a pick or share are being made ready for the draft. Start waits for them. */
  val preparing: Int,
  /** Whether the picked host takes images. */
  val takesImages: Boolean,
  /** This device could not read what images it stored for the draft. They are kept, Start goes without them, and [NewThreadHandle.retryImages] tries again. */
  val imagesUnread: Boolean,
  /** This device could not store the draft as it is now. It is tried again with the next change, or by [NewThreadHandle.saveAgain]. */
  val unsaved: Boolean,
  val locked: Boolean,
  val phase: LaunchPhase,
  /** Why [start] would do nothing right now. Empty when it would launch. */
  val blockers: Set<StartBlocker>,
  /** False while the providers are this device's record and the host has not confirmed them in this run. */
  val factsLive: Boolean,
  /** The draft was opened in another place, and this one shows nothing of it any more. */
  val elsewhere: Boolean,
) {
  val canStart: Boolean
    get() = blockers.isEmpty() && !phase.holdsDraft

  /** The workspace to show as picked: none while [workspaceDefault] is not settled, since [workspace] is only a stand-in then. */
  val settledWorkspace: WorkspaceMode?
    get() = workspace.takeIf { workspaceDefault == WorkspaceDefault.Settled }
}

/** [folder] is the end of [path] that tells it from the other projects with the same title, when there are any. */
data class ProjectChoice(val pick: ProjectPick, val title: String, val path: String?, val isScratch: Boolean = false, val folder: String? = null)

sealed interface ProjectPick {
  data class Existing(val id: ProjectId) : ProjectPick

  /** The host's scratch project: a folder of its own, made on first use. */
  data object Scratch : ProjectPick
}

data class ModelPick(val instanceId: String, val model: String, val options: List<ModelOption>? = null)

enum class WorkspaceMode { Local, NewWorktree }

enum class WorkspaceDefault { Settled, Reading, Unreadable }

enum class StartBlocker {
  NoHost, HostOffline, NeedsPairing, NoProject, NoModel, RuntimeUnsupported, PlanUnsupported, WorkspaceUnsupported,

  /** The project's t3.json names the workspace and is still being read. A workspace the user picks starts at once. */
  WorkspaceDefaultReading,

  /** The project's t3.json names the workspace and could not be read. A workspace the user picks starts. */
  WorkspaceDefaultUnreadable,

  /** The host is still listing the branches a new worktree could start from. A branch the user picks starts at once. */
  BranchesReading,

  /** The host did not list its branches, or not in time. Picking the project again asks once more. */
  BranchesUnreadable,

  /** The repository has no commit a new worktree could start from. */
  NoCommits,

  /** The repository names no default branch and has none checked out, so the user has to pick one. */
  NoBase,

  /** The draft holds images and the host does not take uploads. */
  ImagesUnsupported,

  /** Images of a pick or share are still being made ready for the draft. */
  ImagesPreparing,

  /** The draft's images are being read from this device's storage. */
  ImagesLoading,

  /** The draft's images together are past what a host takes in one message. */
  ImagesTooLarge,

  /** The draft holds more images than one message takes. */
  TooManyImages,

  /** The text is longer than a host takes in one message. */
  MessageTooLong,

  /** Neither text nor an image. */
  EmptyMessage,
}

sealed interface LaunchPhase {
  data object Editing : LaunchPhase

  data object Starting : LaunchPhase

  /** The host made the thread with the first message. The draft is over. */
  data class Started(val ref: ThreadRef) : LaunchPhase

  /** [message] is the host's own words when it gave any. */
  data class Failed(val reason: LaunchFailure, val message: String?) : LaunchPhase
}

/** Whether the draft is out of the user's hands. */
val LaunchPhase.holdsDraft: Boolean
  get() = this == LaunchPhase.Starting || this is LaunchPhase.Started

enum class LaunchFailure {
  /** Nothing left this device. */
  Offline,

  /** The host, project or another choice changed after the screen showed it. Nothing was sent. */
  Changed,

  /** This device could not store the launch before sending it, so nothing was sent. */
  NotSaved,

  /** This device could not remove the stored draft, so all of it is still there. */
  NotCleared,

  /** Start was tapped while the draft's images were being read, and there are some the screen had not shown. Nothing was sent. */
  ImagesFound,

  /** Start was tapped while the draft's images were being read, and they could not be. Nothing was sent. */
  ImagesUnread,

  /** This device's grant may not start threads. */
  NotPermitted,

  /** The host answered no and proved it made nothing. The draft is open again, and trying it again never makes a second thread. */
  Refused,

  /** The host cannot start a worktree from the branch the phase's message names, and made nothing. The draft is open again. */
  BaseRefused,

  /**
   * It left and no answer came, or the app stopped while it was out, or the host answered with an error that does not prove it
   * made nothing; then the phase's message is not null. Trying again sends the same launch.
   */
  Unconfirmed,

  /** The host answered with something this build cannot read. It may have made the thread. */
  Unreadable,

  /** An image could not go to the host as it is. Nothing was sent. */
  ImageRefused,

  /** The images could not be put on the host yet. Nothing was sent; trying again uploads them again. */
  ImagesNotUploaded,

  /** An earlier version of the app stored this launch and this one cannot read it. It is kept exactly as it is. */
  DraftUnreadable,
}
