package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.ThreadStreamCodec
import dev.deepu.fast.core.wire.readMembers
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Holds the app's one launch draft, saves it, and launches it. The draft's ids are minted once and
 * kept until the host made the thread or the user left the draft behind, and the launch text is
 * stored before it is sent, so every retry, in this process or the next, is the same launch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Launcher(
  private val scope: CoroutineScope,
  stored: StoredLaunchDraft?,
  private val save: suspend (StoredLaunchDraft) -> Unit,
  private val port: (EnvironmentId) -> HostPort?,
  private val hosts: StateFlow<List<EnvironmentModel>>,
  private val facts: StateFlow<Map<EnvironmentId, HostFacts>>,
  private val shell: (EnvironmentId) -> StateFlow<ShellView>?,
  private val newId: () -> String,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
  private val seedLaunch: (EnvironmentId, ThreadId, ThreadState) -> Unit = { _, _, _ -> },
) {
  class State(val draft: Draft, val phase: LaunchPhase)

  private val states = MutableStateFlow(initial(stored))
  private val dirty = Channel<Unit>(Channel.CONFLATED)
  @Volatile private var cachedIndex: Pair<ShellState, ShellIndex>? = null

  private fun indexOf(state: ShellState?): ShellIndex? {
    if (state == null) return null
    val held = cachedIndex
    if (held != null && held.first === state) return held.second
    return ShellIndex.of(state).also { cachedIndex = state to it }
  }

  val state: StateFlow<State> = states.asStateFlow()

  init {
    scope.launch {
      for (signal in dirty) {
        delay(saveDelayMs)
        write(states.value.draft)
      }
    }
  }

  fun open(): NewThreadHandle {
    while (true) {
      val now = states.value
      val settled = now.phase is LaunchPhase.Started || (now.phase is LaunchPhase.Failed && now.draft.sent == null)
      if (!settled || states.compareAndSet(now, State(now.draft, LaunchPhase.Editing))) break
    }
    return LiveNewThread(this)
  }

  /** The model as it is now, from memory only. */
  fun present(): NewThreadModel {
    val now = states.value
    val all = hosts.value
    val host = NewThreadPresenter.hostOf(now.draft, all)
    return NewThreadPresenter.present(now.draft, now.phase, all, host?.let { facts.value[it.id] }, indexOf(host?.let { shell(it.id)?.value?.state }))
  }

  /** Keeps [target] equal to the model until the returned job is cancelled. The shell is indexed once per shell state, not per keystroke. */
  fun follow(target: MutableStateFlow<NewThreadModel>): Job =
    scope.launch {
      val selected =
        combine(states, hosts) { now, all -> NewThreadPresenter.hostOf(now.draft, all)?.id?.let(shell) }.distinctUntilChanged { a, b -> a === b }
      val shells = selected.flatMapLatest { views -> views?.map { it.state } ?: flowOf(null) }.distinctUntilChanged { a, b -> a === b }
      combine(states, hosts, facts, shells) { now, all, known, held ->
        val host = NewThreadPresenter.hostOf(now.draft, all)
        NewThreadPresenter.present(now.draft, now.phase, all, host?.let { known[it.id] }, indexOf(held))
      }.collect { target.value = it }
    }

  fun change(block: (Draft) -> Draft?) {
    while (true) {
      val now = states.value
      if (now.phase == LaunchPhase.Starting || now.draft.sent != null) return
      val next = block(now.draft) ?: return
      if (next == now.draft) return
      if (states.compareAndSet(now, State(next.copy(revision = now.draft.revision + 1), LaunchPhase.Editing))) break
    }
    dirty.trySend(Unit)
  }

  fun start() {
    val now = states.value
    if (now.phase == LaunchPhase.Starting) return
    val all = hosts.value
    val host = NewThreadPresenter.hostOf(now.draft, all) ?: return
    val known = facts.value[host.id]
    val index = indexOf(shell(host.id)?.value?.state)
    val resolved = NewThreadPresenter.resolve(now.draft, all, known, index)
    val text = now.draft.sent?.initialMessage?.text ?: now.draft.text
    if (!NewThreadPresenter.canStart(resolved, text, now.phase)) return
    if (!states.compareAndSet(now, State(now.draft, LaunchPhase.Starting))) return
    scope.launch { launch(host.id, now.draft, resolved) }
  }

  fun editAgain() = leave { draft -> draft.copy(text = draft.sent?.initialMessage?.text ?: draft.text) }

  fun discard() = leave { draft -> draft.copy(text = "") }

  /** A forgotten host takes its picks and any launch still out to it with it. The text stays. */
  fun hostGone(env: EnvironmentId) {
    while (true) {
      val now = states.value
      if (now.draft.environment != env) return
      val draft = now.draft
      val next = draft.copy(revision = draft.revision + 1, environment = null, project = null, model = null, workspace = null, text = draft.sent?.initialMessage?.text ?: draft.text, sent = null)
      val ids = if (draft.sent != null) fresh(next) else next
      if (states.compareAndSet(now, State(ids, if (now.phase == LaunchPhase.Starting) now.phase else LaunchPhase.Editing))) break
    }
    dirty.trySend(Unit)
  }

  fun flush() {
    scope.launch { write(states.value.draft) }
  }

  private fun leave(edit: (Draft) -> Draft) {
    while (true) {
      val now = states.value
      if (now.phase == LaunchPhase.Starting) return
      val next = fresh(edit(now.draft)).copy(revision = now.draft.revision + 1, sent = null)
      if (states.compareAndSet(now, State(next, LaunchPhase.Editing))) break
    }
    dirty.trySend(Unit)
  }

  private suspend fun launch(env: EnvironmentId, draft: Draft, resolved: Resolved) {
    val lane = port(env) ?: return settle(draft, LaunchPhase.Failed(LaunchFailure.Offline, null), left = draft.sent != null)
    var mayHaveLeft = draft.sent != null
    val launch =
      draft.sent
        ?: run {
          val projectId =
            when (val project = resolved.project) {
              is ProjectPick.Existing -> project.id
              ProjectPick.Scratch ->
                when (val made = lane.call(PlainRpcs.ensureScratch, Unit)) {
                  is Outcome.Ok -> made.value.projectId
                  else -> return settle(draft, failed(made), left = false)
                }
              null -> return settle(draft, LaunchPhase.Editing, left = false)
            }
          val built = NewThreadPresenter.launchOf(draft, resolved, projectId) ?: return settle(draft, LaunchPhase.Editing, left = false)
          val locked = draft.copy(environment = env, revision = draft.revision + 1, sent = built)
          if (!replace(draft, locked)) return
          write(locked)
          built
        }
    val outcome = lane.call(LAUNCH_WITH_PROJECTION, launch)
    if (outcome !is Outcome.Offline && outcome !is Outcome.NotPermitted) mayHaveLeft = true
    val current = states.value.draft
    when (outcome) {
      is Outcome.Ok -> {
        outcome.value.projection?.let { seedLaunch(env, outcome.value.threadId, it) }
        val next = fresh(current).copy(revision = current.revision + 1, environment = env, project = ProjectPick.Existing(launch.projectId), text = "", sent = null)
        states.value = State(next, LaunchPhase.Started(ThreadRef(env, outcome.value.threadId)))
        write(next)
      }
      else -> settle(current, failed(outcome), left = mayHaveLeft)
    }
  }

  private suspend fun settle(draft: Draft, phase: LaunchPhase, left: Boolean) {
    val next = if (left || draft.sent == null) draft else draft.copy(revision = draft.revision + 1, sent = null)
    states.value = State(next, phase)
    if (next !== draft) write(next)
  }

  private fun replace(expected: Draft, next: Draft): Boolean {
    val now = states.value
    return now.draft == expected && states.compareAndSet(now, State(next, LaunchPhase.Starting))
  }

  private fun failed(outcome: Outcome<*>): LaunchPhase =
    when (outcome) {
      is Outcome.Ok -> LaunchPhase.Editing
      is Outcome.Refused -> LaunchPhase.Failed(LaunchFailure.Refused, outcome.message)
      Outcome.Offline -> LaunchPhase.Failed(LaunchFailure.Offline, null)
      Outcome.NotPermitted -> LaunchPhase.Failed(LaunchFailure.NotPermitted, null)
      Outcome.Unconfirmed -> LaunchPhase.Failed(LaunchFailure.Unconfirmed, null)
      is Outcome.Unreadable -> LaunchPhase.Failed(LaunchFailure.Unreadable, null)
    }

  private fun fresh(draft: Draft): Draft = draft.copy(threadId = ThreadId(newId()), commandId = newId(), messageId = MessageId(newId()))

  private suspend fun write(draft: Draft) {
    try {
      save(draft.stored())
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun initial(stored: StoredLaunchDraft?): State {
    if (stored == null) return State(Draft(0, null, null, null, null, null, null, "", ThreadId(newId()), newId(), MessageId(newId()), null), LaunchPhase.Editing)
    val sent =
      stored.sent?.let { text ->
        try {
          LaunchThread.read(JsonReader(text))
        } catch (failure: RuntimeException) {
          onError(failure)
          null
        }
      }
    val draft =
      Draft(
        revision = stored.revision,
        environment = stored.environment?.let(::EnvironmentId),
        project = if (stored.scratch) ProjectPick.Scratch else stored.project?.let { ProjectPick.Existing(ProjectId(it)) },
        model = if (stored.instanceId != null && stored.model != null) ModelPick(stored.instanceId, stored.model) else null,
        runtime = stored.runtime?.let { name -> RuntimeMode.entries.firstOrNull { it.name == name } },
        plan = stored.plan,
        workspace = stored.workspace?.let { name -> WorkspaceMode.entries.firstOrNull { it.name == name } },
        text = stored.text,
        threadId = ThreadId(stored.threadId),
        commandId = stored.commandId,
        messageId = MessageId(stored.messageId),
        sent = sent,
      )
    if (stored.sent != null && sent == null) return State(fresh(draft).copy(revision = draft.revision + 1), LaunchPhase.Editing)
    return State(draft, if (sent != null) LaunchPhase.Failed(LaunchFailure.Unconfirmed, null) else LaunchPhase.Editing)
  }

  private fun Draft.stored(): StoredLaunchDraft =
    StoredLaunchDraft(
      revision = revision,
      environment = environment?.value,
      project = (project as? ProjectPick.Existing)?.id?.value,
      scratch = project == ProjectPick.Scratch,
      instanceId = model?.instanceId,
      model = model?.model,
      runtime = runtime?.name,
      plan = plan,
      workspace = workspace?.name,
      text = text,
      threadId = threadId.value,
      commandId = commandId,
      messageId = messageId.value,
      sent = sent?.let { StringBuilder(512).also(it::write).toString() },
    )

  private class LaunchedReply(val threadId: ThreadId, val projection: ThreadState?)

  private object LaunchedKeys : KeyTable("LaunchedReply") {
    val threadId = key("threadId")
    val resumed = key("resumed")
    val sequence = key("sequence")
    val projection = key("projection")
  }

  private companion object {
    val LAUNCH_WITH_PROJECTION =
      Rpc(PlainRpcs.launchThread.tag, LaunchThread::write) { r ->
        var threadId: ThreadId? = null
        var resumed: Boolean? = null
        var sequence: Long? = null
        var projStart = -1
        var projEnd = -1
        r.readMembers(LaunchedKeys) { key ->
          when (key) {
            LaunchedKeys.threadId -> threadId = ThreadId(r.readString())
            LaunchedKeys.resumed -> resumed = r.readBoolean()
            LaunchedKeys.sequence -> sequence = if (r.readNull()) null else r.readLong()
            LaunchedKeys.projection -> {
              if (r.isObject()) {
                projStart = r.pos
                r.skipValue()
                projEnd = r.pos
              } else {
                r.skipValue()
              }
            }
            else -> r.skipValue()
          }
        }
        val id = threadId ?: r.fail("missing Launched.threadId")
        resumed ?: r.fail("missing Launched.resumed")
        val projection =
          if (projStart >= 0 && projEnd > projStart) {
            runCatching { ThreadStreamCodec(id).decodeProjection(r.text, projStart, projEnd, sequence?.let(::Seq) ?: Seq.None) }.getOrNull()
          } else {
            null
          }
        LaunchedReply(id, projection)
      }
  }
}

@OptIn(ExperimentalAtomicApi::class)
internal class LiveNewThread(private val launcher: Launcher) : NewThreadHandle {
  private val open = AtomicBoolean(true)
  private val models = MutableStateFlow(launcher.present())
  private val following = launcher.follow(models)

  override val model: StateFlow<NewThreadModel> = models.asStateFlow()

  override fun pickHost(environment: EnvironmentId) = change { if (it.environment == environment) it else it.copy(environment = environment, project = null, model = null, workspace = null) }

  override fun pickProject(pick: ProjectPick) = change { it.copy(environment = models.value.host, project = pick) }

  override fun pickModel(pick: ModelPick) = change { it.copy(environment = models.value.host, model = pick) }

  override fun pickRuntime(mode: RuntimeMode) = change { it.copy(runtime = mode) }

  override fun pickPlan(on: Boolean) = change { it.copy(plan = on) }

  override fun pickWorkspace(mode: WorkspaceMode) = change { it.copy(workspace = mode) }

  override fun edit(text: String) = change { it.copy(text = text) }

  override fun start() {
    if (open.load()) launcher.start()
  }

  override fun editAgain() {
    if (open.load()) launcher.editAgain()
  }

  override fun discard() {
    if (open.load()) launcher.discard()
  }

  override fun close() {
    if (open.exchange(false)) following.cancel()
  }

  private fun change(block: (Draft) -> Draft) {
    if (open.load()) launcher.change(block)
  }
}

internal class EndedNewThread : NewThreadHandle {
  override val model: StateFlow<NewThreadModel> =
    MutableStateFlow(
      NewThreadModel(
        hosts = emptyList(), host = null, projects = emptyList(), project = null, providers = emptyList(), model = null, runtimes = emptyList(), runtime = RuntimeMode.FullAccess,
        canPlan = false, plan = false, workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.Local, text = "", locked = false, phase = LaunchPhase.Editing,
        blockers = setOf(StartBlocker.NoHost), factsLive = false,
      )
    ).asStateFlow()

  override fun pickHost(environment: EnvironmentId) = Unit

  override fun pickProject(pick: ProjectPick) = Unit

  override fun pickModel(pick: ModelPick) = Unit

  override fun pickRuntime(mode: RuntimeMode) = Unit

  override fun pickPlan(on: Boolean) = Unit

  override fun pickWorkspace(mode: WorkspaceMode) = Unit

  override fun edit(text: String) = Unit

  override fun start() = Unit

  override fun editAgain() = Unit

  override fun discard() = Unit

  override fun close() = Unit
}
