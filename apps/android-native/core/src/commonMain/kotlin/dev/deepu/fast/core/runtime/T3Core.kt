package dev.deepu.fast.core.runtime

import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.ActionsModel
import dev.deepu.fast.core.actions.ArchivedHandle
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.auth.PairingTarget
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.ConnectPlan
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.engine.AheadLimits
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.WorkspaceFiles
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.Shared
import dev.deepu.fast.core.newthread.UnsentThread
import dev.deepu.fast.core.persist.CacheBudget
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.pulls.PullRequestDiffTransport
import dev.deepu.fast.core.pulls.PullRequestsStore
import dev.deepu.fast.core.setup.SetupProgress
import dev.deepu.fast.core.terminal.TerminalHost
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The app's one entry into T3 Code: every paired host, their merged thread list, and a handle per open thread. */
interface T3Core {
  val runtime: T3Core get() = this
  val startup: StateFlow<Startup>
  val environments: StateFlow<List<EnvironmentModel>>
  val threads: StateFlow<ThreadListModel>

  /** What each paired host offers, from this device's last record of it until its session says otherwise. Stored facts load after the first frame, even offline. */
  val facts: StateFlow<Map<EnvironmentId, HostFacts>>

  fun shell(environment: EnvironmentId): StateFlow<ShellView>?

  fun tools(environment: EnvironmentId): HostTools

  fun cloudAccount(http: CloudHttp, appVersion: String): CloudAccountEngine
  fun connectRoutes(): List<ConnectRoute>
  suspend fun attachConnect(account: CloudAccountEngine, access: CloudDial.Connected)
  suspend fun applyConnectPlan(planner: (List<ConnectRoute>) -> ConnectPlan)

  fun terminals(environment: EnvironmentId): TerminalHost?

  fun pullRequests(scope: CoroutineScope, diff: PullRequestDiffTransport? = null): PullRequestsStore

  val followUp: StateFlow<FollowUp>

  fun followUp(followUp: FollowUp)

  /** Thread actions in flight, failed, or with a result to read. */
  val actions: StateFlow<ActionsModel>

  /**
   * Main-safe, never suspends, never throws. The list shows the result on its next frame. A host that cannot be reached
   * gets it once it is back, also after a restart; Rename, Delete and the run commands fail instead. A refusal puts the row
   * back and the action says why. Null when the host is not open or the command would change nothing. With [choices], what
   * the user looked at when they chose, nothing happens to a thread that has something newer for them.
   */
  fun perform(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices? = null): ActionId?

  /** Main-safe. Takes back the newest [ActionsModel.done], back to where the thread stood. Null when nothing has to go to the host for it. */
  fun undo(id: ActionId): ActionId?

  /** Main-safe. What the user can do with [ref] as the list shows it now, or null for a thread that is not in the list. */
  fun choices(ref: ThreadRef): ThreadChoices?

  /** Sends a failed action again, under the same command id unless the host refused it, so the host never applies it twice. */
  fun retryAction(id: ActionId)

  /** Forgets a failed action, a result the user has read, or the [ActionsModel.done] they saw. An action still under way stays. */
  fun dismissAction(id: ActionId)

  /**
   * What the host says about the try at [ref]'s worktree that [setups], the thread's own
   * [dev.deepu.fast.core.present.ThreadModel.setup], is on, or null until it says something. Cold: it asks only while collected,
   * and stops asking once that setup has worked and the host has nothing left to send.
   */
  fun worktreeSetup(ref: ThreadRef, setups: Flow<SetupModel?>): Flow<SetupProgress?>

  /** Main-safe. Reads [environment]'s archived threads from the host once; [ArchivedHandle.close] it when the screen goes. */
  fun archived(environment: EnvironmentId): ArchivedHandle

  /**
   * Opens the new-thread draft [draft], or an empty one when there is none by that name or none is named. Main-safe and never
   * suspends. Its model updates as host facts arrive. Before Ready it is an ended handle. A draft nobody has open that holds
   * neither text nor images is not kept.
   */
  fun newThread(draft: String? = null): NewThreadHandle

  /** The new threads this device holds that no screen shows and no host lists yet, latest first. */
  val unsent: StateFlow<List<UnsentThread>>

  /**
   * Puts what another app shared into the draft [into], the one open in the window it came to, when that can take all of it, or
   * else into a draft of its own named [id]. Answers once the text is stored. Handing over the same share again adds only what is
   * missing. Null before Ready.
   */
  suspend fun share(id: String, text: String, images: List<ImageSource>, into: String? = null): Shared?

  /** Starts a draft whose start failed again, as it was asked for. False when the draft has to be opened for that. */
  fun startAgain(draft: String): Boolean

  /** Hides a draft at once and removes it a little later, unless [bringBack] comes first. False when it is starting or gone. */
  fun throwAway(draft: String): Boolean

  fun bringBack(draft: String)

  /** Returns at once. The first call starts the core. Stored host facts wait for [firstFrame] when supplied. */
  fun start(firstFrame: Deferred<Unit>? = null)

  fun lifecycle(event: AppLifecycle)

  fun network(event: NetworkEvent)

  /** Whether the network in use costs the user money or data. Until told otherwise the core assumes it does. */
  fun metered(metered: Boolean)

  fun slowLink(slow: Boolean) = Unit

  val conserveData: StateFlow<Boolean>
    get() = DEFAULT_CONSERVE_DATA

  /**
   * Main-safe and cheap. The user touched the screen, so fewer threads are read in the background for a moment, a host on it
   * that was not heard for a moment is checked now, and a lost one whose thread is open is tried again.
   */
  fun touched()

  fun setScrollActive(active: Boolean) = Unit

  fun trimMemory(pressure: MemoryPressure)

  /**
   * Main-safe, never suspends, never blocks, never throws. Before Ready, or for a host that is not
   * open, it returns an ended handle. The returned handle takes the thread's draft from every
   * handle opened before it (see [ThreadHandle]).
   */
  fun thread(ref: ThreadRef): ThreadHandle

  fun threadConfirmed(ref: ThreadRef): Flow<Boolean>

  /** Answers given on a parent's screen, each until it is settled or the user dismisses it. They outlive the screen, the card and the child. */
  val childAnswers: StateFlow<List<ChildAnswer>>

  /**
   * Main-safe. Holds [child]'s requests open for [parent]'s screen without touching the child's draft. Null when the host is
   * not open. [ChildRequests.close] it when the card goes.
   */
  fun childRequests(parent: ThreadRef, child: AskingChild): ChildRequests?

  /** Applied only while the answer's operation says `canRetry`. */
  fun retryAnswer(answer: ChildAnswer)

  fun dismissAnswer(answer: ChildAnswer)

  fun host(environment: EnvironmentId): HostHandle?

  /**
   * A file that shows one image of a message on [environment]: the copy this device sent, or one fetched from the host.
   * Null when none can be had now; asking again tries again. Never throws.
   */
  suspend fun imageFile(environment: EnvironmentId, ref: ImageRef): ImageFile?

  suspend fun cachedImageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? = null

  /** The file [imageFile] gave for [ref] could not be shown, so the next ask fetches the image again. Never throws. */
  suspend fun imageUnreadable(environment: EnvironmentId, ref: ImageRef)

  /**
   * Main-safe, returns at once. Names [environment] on this device only; [EnvironmentModel.label]
   * shows it right away and it outlives pairing again. Null or blank goes back to the host's own label.
   */
  fun rename(environment: EnvironmentId, nickname: String?)

  /** The files of [workspace]. Close the handle with the screen that shows them. */
  fun files(workspace: Workspace): WorkspaceFiles

  /** Adds [text] to the end of [ref]'s unsent message, whether or not that thread is on screen. False when there is no such host. */
  fun addToDraft(ref: ThreadRef, text: String): Boolean

  fun prefetch(ref: ThreadRef)

  fun cancelPrefetch(ref: ThreadRef)

  /** What [ref] or a child thread below it waits on the user for, or null while nothing does. */
  fun waitsFor(ref: ThreadRef): Flow<ChildAsk?>

  /** The folder [ref] works in now, which can change while its files are open. Null while this device does not know it. */
  fun folderOf(ref: ThreadRef): Flow<ThreadFolder?>

  /** How many rows the Settled shelf currently wants to show, or 0 while collapsed. */
  fun settledDemand(visibleCount: Int) = Unit

  /** Retries any failed older-settled page fetch. */
  fun retryOlderSettled() = Unit

  /** The thread's title as its paired host last listed it, or null when this client does not know the thread. */
  fun threadTitle(ref: ThreadRef): String?

  /**
   * Asks the host at [target] who it is, then spends the code there. It ends on its own when the host stops answering, and
   * cancelling calls it off until the host granted the code; from then on it returns what became of it. Throws nothing else.
   */
  suspend fun pair(target: PairingTarget): PairResult

  suspend fun pair(link: String): PairResult =
    when (val parsed = PairingLinks.parse(link)) {
      is PairingParse.Ok -> pair(parsed.target)
      is PairingParse.Invalid -> PairResult.Failed(PairFailure.InvalidLink, parsed.reason)
    }

  /** Never throws. */
  suspend fun forget(environment: EnvironmentId): ForgetResult

  /** Never throws. Deletes what an [ForgetResult.Unfinished] forget left on this device, and no paired host's data. True once nothing is left. */
  suspend fun finishForgetting(): Boolean

  /** Never throws. When something could not be removed, startup becomes [Startup.Failed] with [StartupFailure.ResetIncomplete] and reset can run again. */
  suspend fun reset()

  /** Never throws. From [StartupFailure.StorageUnopenable], opens the stores again and keeps everything on them; otherwise does nothing. */
  suspend fun retry()
}

enum class AppLifecycle { Foreground, Background }

enum class NetworkEvent { Available, Unavailable }

enum class MemoryPressure { Background, Low }

sealed interface Startup {
  data object Loading : Startup

  data object Ready : Startup

  /** [T3Core.retry] works from [StartupFailure.StorageUnopenable]. [T3Core.reset] works from here. */
  data class Failed(val reason: StartupFailure) : Startup
}

enum class StartupFailure {
  /** user.db cannot be opened, or cache.db cannot be created. Nothing was removed. */
  StorageUnopenable,

  /** A reset could not remove everything. Some local data may still be on the device. */
  ResetIncomplete,
}

/** [label] is this device's nickname for the host when it has one, else [hostLabel], what the host called itself when paired. */
data class EnvironmentModel(
  val id: EnvironmentId,
  val label: String,
  val origin: String,
  val link: LinkStatus,
  val session: SessionModel = SessionModel.Renewing,
  val hostLabel: String = label,
)

sealed interface SessionModel {
  data object Renewing : SessionModel
  data class SignedOut(val why: SignOutReason) : SessionModel
}

enum class SignOutReason { LegacyBearer, Expired, Revoked, KeyLost, Refused, ClockSkew }

enum class LinkStatus { Connecting, Online, Offline, NeedsPairing, Failed }

sealed interface PairResult {
  data class Paired(val environment: EnvironmentId) : PairResult

  data class Failed(val reason: PairFailure, val message: String) : PairResult
}

enum class ForgetResult {
  Forgotten,

  /** The host is gone, but some of what it left on this device could not be deleted yet. [T3Core.finishForgetting] tries again, and so does the next start. */
  Unfinished,

  /** Nothing was forgotten. The host is still paired. */
  Failed,
}

/** One set for the whole process, shared by every engine. [files] reads and cuts up project files, which can take long enough to hold up a host. */
class CoreDispatchers(
  val engine: EngineDispatchers,
  val storage: StorageDispatchers,
  val registry: CoroutineDispatcher,
  val files: CoroutineDispatcher = registry,
  val background: CoroutineDispatcher = engine.decode,
) {
  companion object
}

/**
 * Everything the core takes from its platform. [nowMs] is wall time, only for what is stored or
 * compared with what the host or the disk said. [elapsedMs] is monotonic, for every interval.
 */
class CorePlatform(
  val driver: SQLiteDriver,
  val paths: StoragePaths,
  val files: DatabaseFiles,
  val fileExists: (String) -> Boolean,
  val vault: SecretVault,
  val proofKeys: ProofKeys,
  val sockets: WireSocketFactory,
  val http: HttpTransport,
  val scope: CoroutineScope,
  val dispatchers: CoreDispatchers,
  val nowMs: () -> Long,
  val elapsedMs: () -> Long,
  val newId: () -> String,
  val onError: (Throwable) -> Unit,
  /** Names the installed app build. What was stored by another build's wire readers is asked for again. Read once, off the main thread. */
  val appBuild: () -> String,
  val bounds: EngineBounds = EngineBounds(),
  /** Which threads are read before the user opens them, and how gently. */
  val ahead: AheadLimits = AheadLimits(),
  /** All bytes this app ever received, on any connection. It tells a big thread still arriving on a slow link from one that stopped. A constant means the platform cannot say. */
  val receivedBytes: () -> Long = { 0 },
  /** Where image files are written and fetched. */
  val blobs: Blobs = Blobs.NONE,
  /** Whether the screen is on, whichever app is on it. */
  val screenOn: () -> Boolean = { false },
  val cacheBudget: CacheBudget = CacheBudget(),
)

private val DEFAULT_CONSERVE_DATA = MutableStateFlow(false)

fun T3Core(platform: CorePlatform): T3Core = Registry(platform)



fun T3Core.startupHasConnectSelections(): Boolean? = (runtime as? Registry)?.startupHasConnectSelections()

suspend fun T3Core.connectSelections() = (runtime as Registry).selections()

suspend fun T3Core.removeConnectSelections(stale: Map<String, Long>) = (runtime as Registry).withUser { it.removeConnectSelections(stale) }

suspend fun T3Core.clearConnectSelections() = (runtime as Registry).withUser { it.clearConnectSelections() }

fun T3Core.connectPackageName(name: String) {
  (runtime as Registry).packageName = name
}
