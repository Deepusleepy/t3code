package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.domain.RuntimeMode
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@OptIn(ExperimentalAtomicApi::class)
internal class LiveNewThread(private val launcher: Launcher, private val held: LaunchDraft) : NewThreadHandle {
  private val open = AtomicBoolean(true)
  private val models = MutableStateFlow(held.present())
  private val following = held.follow(models)

  override val draft: String
    get() = held.id

  override val model: StateFlow<NewThreadModel> = models.asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> = if (open.load()) held.take(images) else CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) {
    if (open.load()) held.detach(id)
  }

  override fun retryImages() {
    if (open.load()) held.retryImages()
  }

  override fun saveAgain() {
    if (open.load()) held.saveAgain()
  }

  override fun pickHost(environment: EnvironmentId) {
    if (!open.load() || !held.state.value.isOpen) return
    change { if (it.environment == environment) it else held.holdingShownProject(it.copy(environment = environment, project = null, model = null, workspace = null, needsHost = false)) }
    launcher.startsAt(environment, held.state.value.draft.project)
  }

  override fun pickProject(pick: ProjectPick) {
    val host = models.value.host
    change { it.copy(environment = host, project = pick) }
    if (!open.load() || !held.state.value.isOpen) return
    launcher.startsAt(host, pick)
    launcher.files.readAgain(host, pick)
  }

  override fun pickModel(pick: ModelPick) {
    change { it.copy(environment = models.value.host, model = pick, lastModel = pick) }
    if (open.load() && held.state.value.isOpen) launcher.runsOn(pick)
  }

  override fun pickRuntime(mode: RuntimeMode) = change { it.copy(environment = it.environment ?: models.value.host, runtime = mode) }

  override fun pickPlan(on: Boolean) = change { it.copy(environment = it.environment ?: models.value.host, plan = on) }

  override fun pickWorkspace(mode: WorkspaceMode) = change { it.copy(environment = it.environment ?: models.value.host, workspace = mode) }

  override fun edit(text: String) = change { NewThreadPresenter.edited(it, models.value, text) }

  override fun takeArrived(): String {
    if (!open.load()) return ""
    return held.takeArrived().also { sync() }
  }

  override fun start(seen: NewThreadModel, text: String) {
    if (!open.load()) return
    held.start(this, seen, text)
    sync()
  }

  override fun editAgain() {
    if (!open.load()) return
    held.editAgain()
    sync()
  }

  override fun close() {
    if (!open.exchange(false)) return
    following.cancel()
    launcher.closed(held, this)
  }

  private fun change(block: (Draft) -> Draft) {
    if (!open.load()) return
    held.change(block)
    sync()
  }

  /** Shows the draft as it is now at once, never over a newer model the follower already showed. */
  private fun sync() {
    while (true) {
      val shown = models.value
      val now = held.state.value
      val model = held.present(now)
      if (held.state.value === now && models.compareAndSet(shown, model)) return
    }
  }
}

internal class EndedNewThread(override val draft: String) : NewThreadHandle {
  override val model: StateFlow<NewThreadModel> =
    MutableStateFlow(
      NewThreadModel(
        hosts = emptyList(), host = null, projects = emptyList(), project = null, providers = emptyList(), model = null, runtimes = emptyList(), runtime = RuntimeMode.FullAccess,
        canPlan = false, plan = false, workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.Local, workspaceDefault = WorkspaceDefault.Settled, text = "", arrived = "", images = emptyList(), preparing = 0,
        takesImages = false, imagesUnread = false, unsaved = false, locked = false, phase = LaunchPhase.Editing, blockers = setOf(StartBlocker.NoHost), factsLive = false,
      )
    ).asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> = CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) = Unit

  override fun retryImages() = Unit

  override fun saveAgain() = Unit

  override fun pickHost(environment: EnvironmentId) = Unit

  override fun pickProject(pick: ProjectPick) = Unit

  override fun pickModel(pick: ModelPick) = Unit

  override fun pickRuntime(mode: RuntimeMode) = Unit

  override fun pickPlan(on: Boolean) = Unit

  override fun pickWorkspace(mode: WorkspaceMode) = Unit

  override fun edit(text: String) = Unit

  override fun takeArrived(): String = ""

  override fun start(seen: NewThreadModel, text: String) = Unit

  override fun editAgain() = Unit

  override fun close() = Unit
}
