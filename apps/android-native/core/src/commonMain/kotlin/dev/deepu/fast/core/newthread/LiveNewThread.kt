package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.picker.RunSettings
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [held] as one screen writes it, until that screen closes or another one opens the draft. [screen] is the name the draft knows this one by. */
@OptIn(ExperimentalAtomicApi::class)
internal class LiveNewThread(private val launcher: Launcher, private val held: LaunchDraft, private val screen: Any) : NewThreadHandle {
  private val open = AtomicBoolean(true)

  private val writes: Boolean
    get() = open.load() && held.state.value.screen === screen

  private val models = MutableStateFlow(held.present(screen = screen))
  private val following = held.follow(models, screen)

  override val draft: String
    get() = held.id

  override val model: StateFlow<NewThreadModel> = models.asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> = if (writes) held.take(images) else CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) {
    if (writes) held.detach(id)
  }

  override fun retryImages() {
    if (writes) held.retryImages()
  }

  override fun saveAgain() {
    if (writes) held.saveAgain()
  }

  override fun pickHost(environment: EnvironmentId, remember: Boolean) {
    if (!writes || !held.state.value.isOpen) return
    change { if (it.environment == environment) it else held.holdingShownProject(it.copy(environment = environment, project = null, model = null, workspace = null, base = null, needsHost = false)) }
    if (remember) launcher.startsAt(environment, held.state.value.draft.project)
  }

  override fun pickProject(pick: ProjectPick, remember: Boolean) {
    val host = models.value.host
    val shown = models.value.project
    change { it.copy(environment = host, project = pick, base = if (pick == shown) it.base else null) }
    if (!writes || !held.state.value.isOpen) return
    if (remember) launcher.startsAt(host, pick)
    launcher.readAgain(host, pick)
  }

  override fun pickModel(pick: ModelPick, remember: Boolean) {
    change { it.copy(environment = models.value.host, model = pick, lastModel = pick) }
    if (remember && writes && held.state.value.isOpen) launcher.runsOn(pick)
  }

  fun applySelection(catalog: HostFacts, target: RunSettings) {
    val pick = target.model ?: return
    if (!writes || !held.state.value.isOpen || models.value.host != catalog.environment) return
    held.catalog(catalog)
    change { it.copy(environment = catalog.environment, model = pick, lastModel = pick, runtime = target.runtime) }
    launcher.runsOn(pick)
  }

  override fun pickRuntime(mode: RuntimeMode) = change { it.copy(environment = it.environment ?: models.value.host, runtime = mode) }

  override fun pickPlan(on: Boolean) = change { it.copy(environment = it.environment ?: models.value.host, plan = on) }

  override fun pickWorkspace(mode: WorkspaceMode) = change { it.copy(environment = it.environment ?: models.value.host, workspace = mode) }

  override fun pickBase(name: String) = change { it.copy(environment = it.environment ?: models.value.host, project = it.project ?: models.value.project, workspace = WorkspaceMode.NewWorktree, base = name) }

  override fun findBranches(query: String): Deferred<List<Branch>?> {
    val shown = models.value
    val root = shown.projects.firstOrNull { it.pick == shown.project }?.path
    val project = shown.project as? ProjectPick.Existing ?: return CompletableDeferred(null)
    if (!writes || shown.host == null || root == null) return CompletableDeferred(null)
    return launcher.findBranches(shown.host, project.id, root, query) {
      writes && models.value.host == shown.host && models.value.project == project
    }
  }

  override fun edit(text: String) = change { NewThreadPresenter.edited(it, models.value, text) }

  override fun takeArrived(): String {
    if (!writes) return ""
    return held.takeArrived().also { sync() }
  }

  override fun start(seen: NewThreadModel, text: String) {
    if (!writes) return
    held.start(screen, seen, text)
    sync()
  }

  override fun editAgain() {
    if (!writes) return
    held.editAgain()
    sync()
  }

  override fun close() = close(left = false)

  override fun leave() = close(left = true)

  private fun close(left: Boolean) {
    if (!open.exchange(false)) return
    following.cancel()
    held.closed(screen, left)
  }

  private fun change(block: (Draft) -> Draft) {
    if (!writes) return
    held.change(block)
    sync()
  }

  /** Shows the draft as it is now at once, never over a newer model the follower already showed. */
  private fun sync() {
    while (true) {
      val shown = models.value
      val now = held.state.value
      val model = held.present(now, screen)
      if (held.state.value === now && models.compareAndSet(shown, model)) return
    }
  }
}

internal class EndedNewThread(override val draft: String) : NewThreadHandle {
  override val model: StateFlow<NewThreadModel> =
    MutableStateFlow(
      NewThreadModel(
        hosts = emptyList(), host = null, projects = emptyList(), project = null, providers = emptyList(), model = null, runtimes = emptyList(), runtime = RuntimeMode.FullAccess,
        canPlan = false, plan = false, workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.Local, workspaceDefault = WorkspaceDefault.Settled, base = null, baseFromRemote = false, branches = emptyList(), hasMoreBranches = false, text = "", arrived = "", images = emptyList(), preparing = 0,
        takesImages = false, imagesUnread = false, unsaved = false, locked = false, phase = LaunchPhase.Editing, blockers = setOf(StartBlocker.NoHost), factsLive = false, elsewhere = false,
      )
    ).asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> = CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) = Unit

  override fun retryImages() = Unit

  override fun saveAgain() = Unit

  override fun pickHost(environment: EnvironmentId, remember: Boolean) = Unit

  override fun pickProject(pick: ProjectPick, remember: Boolean) = Unit

  override fun pickModel(pick: ModelPick, remember: Boolean) = Unit

  override fun pickRuntime(mode: RuntimeMode) = Unit

  override fun pickPlan(on: Boolean) = Unit

  override fun pickWorkspace(mode: WorkspaceMode) = Unit

  override fun pickBase(name: String) = Unit

  override fun findBranches(query: String): Deferred<List<Branch>?> = CompletableDeferred(null)

  override fun edit(text: String) = Unit

  override fun takeArrived(): String = ""

  override fun start(seen: NewThreadModel, text: String) = Unit

  override fun editAgain() = Unit

  override fun close() = Unit

  override fun leave() = Unit
}

fun NewThreadHandle.applySelection(catalog: HostFacts, target: RunSettings) {
  if (this is LiveNewThread) applySelection(catalog, target)
}
