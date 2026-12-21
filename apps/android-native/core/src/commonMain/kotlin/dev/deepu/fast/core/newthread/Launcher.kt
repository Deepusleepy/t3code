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
import dev.deepu.fast.core.lane.wire.ReadProjectFile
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Holds the app's one launch draft, saves it, and launches it. The draft's ids are minted once and
 * kept until the host made the thread or the user left the draft behind, and the launch is stored
 * before it is sent, so every retry, in this process or the next, is the same launch on the same host.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Launcher(
  private val scope: CoroutineScope,
  stored: StoredLaunchDraft?,
  registered: Set<EnvironmentId>?,
  private val save: suspend (StoredLaunchDraft) -> Boolean,
  private val port: (EnvironmentId) -> HostPort?,
  private val hosts: StateFlow<List<EnvironmentModel>>,
  private val facts: StateFlow<Map<EnvironmentId, HostFacts>>,
  private val shell: (EnvironmentId) -> StateFlow<ShellView>?,
  private val newId: () -> String,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
  private val seedLaunch: (EnvironmentId, ThreadId, ThreadState) -> Unit = { _, _, _ -> },
) {
  /** One tap of Start, bound to the host it launches on. Only its own replies may settle the draft. */
  class Attempt(val environment: EnvironmentId)

  /** [attempt] is set exactly while [phase] is Starting. [incoming] is text shared while it is, added to the draft when it ends. */
  class State(val draft: Draft, val phase: LaunchPhase, val attempt: Attempt? = null, val incoming: String = "")

  private val states = MutableStateFlow(initial(stored, registered))
  private val dirty = Channel<Unit>(Channel.CONFLATED)

  /** What each project's t3.json asks for, by host, as last read. Kept across screens and read again once per screen. */
  private val files = MutableStateFlow<Map<EnvironmentId, Map<ProjectId, Boolean>>>(emptyMap())
  private val fileReads = MutableStateFlow<Map<Pair<EnvironmentId, ProjectId>, Int>>(emptyMap())
  @Volatile private var screens = 0
  @Volatile private var cachedIndex: Pair<ShellState, ShellIndex>? = null

  private fun indexOf(state: ShellState?): ShellIndex? {
    if (state == null) return null
    val held = cachedIndex
    if (held != null && held.first === state) return held.second
    return ShellIndex.of(state).also { cachedIndex = state to it }
  }

  val state: StateFlow<State> = states.asStateFlow()

  init {
    if (stored != null && states.value.draft.revision != stored.revision) dirty.trySend(Unit)
    scope.launch {
      for (signal in dirty) {
        delay(saveDelayMs)
        write(states.value.draft)
      }
    }
  }

  fun open(): NewThreadHandle {
    screens++
    while (true) {
      val now = states.value
      val settled = now.phase is LaunchPhase.Started || (now.phase is LaunchPhase.Failed && now.draft.sent == null)
      if (!settled || states.compareAndSet(now, State(now.draft, LaunchPhase.Editing))) break
    }
    return LiveNewThread(this)
  }

  /** The model of [now], from memory only. */
  fun present(now: State = states.value): NewThreadModel {
    val all = hosts.value
    val host = NewThreadPresenter.hostOf(now.draft, all)
    return NewThreadPresenter.present(now.draft, now.phase, now.incoming, all, host?.let { facts.value[it.id] }, indexOf(host?.let { shell(it.id)?.value?.state }), filesOf(host?.id))
  }

  private fun filesOf(environment: EnvironmentId?): Map<ProjectId, Boolean> = environment?.let { files.value[it] }.orEmpty()

  /** Reads [project]'s t3.json from its host once per screen, while the old answer still shows. */
  private fun readFile(environment: EnvironmentId, project: ProjectId, root: String) {
    val key = environment to project
    val screen = screens
    while (true) {
      val asked = fileReads.value
      if (asked[key] == screen) return
      if (fileReads.compareAndSet(asked, asked + (key to screen))) break
    }
    val lane = port(environment) ?: return
    scope.launch {
      val read = lane.call(PlainRpcs.readProjectFile, ReadProjectFile(cwd = root, relativePath = PROJECT_FILE, allowMissing = true))
      if (read is Outcome.Offline || read is Outcome.Unconfirmed) return@launch
      val worktree = (read as? Outcome.Ok)?.value?.let(::worktreeOf)
      files.update { all ->
        val held = all[environment].orEmpty()
        if (held[project] == worktree) all else all + (environment to if (worktree == null) held - project else held + (project to worktree))
      }
    }
  }

  /** Keeps [target] equal to the model until the returned job is cancelled. The shell is indexed once per shell state, not per keystroke. */
  fun follow(target: MutableStateFlow<NewThreadModel>): Job =
    scope.launch {
      val selected =
        combine(states, hosts) { now, all -> NewThreadPresenter.hostOf(now.draft, all)?.id?.let(shell) }.distinctUntilChanged { a, b -> a === b }
      val shells = selected.flatMapLatest { views -> views?.map { it.state } ?: flowOf(null) }.distinctUntilChanged { a, b -> a === b }
      combine(states, hosts, facts, shells, files) { now, all, known, held, read ->
        val host = NewThreadPresenter.hostOf(now.draft, all)
        val hostFacts = host?.let { known[it.id] }
        val index = indexOf(held)
        val resolved = NewThreadPresenter.resolve(now.draft, all, hostFacts, index, host?.let { read[it.id] }.orEmpty())
        val asking = resolved.fileProject
        if (host != null && asking != null) index?.rootOf(asking)?.let { readFile(host.id, asking, it) }
        now to NewThreadPresenter.show(now.draft, now.phase, now.incoming, all, hostFacts, resolved)
      }.collect { (now, model) -> if (states.value === now) target.value = model }
    }

  fun holdingShownProject(draft: Draft): Draft {
    if (draft.text.isBlank() || draft.project != null) return draft
    val all = hosts.value
    val host = NewThreadPresenter.hostOf(draft, all) ?: return draft
    val project = NewThreadPresenter.resolve(draft, all, facts.value[host.id], indexOf(shell(host.id)?.value?.state), filesOf(host.id)).project ?: return draft
    return draft.copy(project = project)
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

  /** Adds [shared] to the text the user writes next. While a launch is out or locked, it waits beside that launch and is never sent with it. */
  fun receive(shared: String) {
    if (shared.isEmpty()) return
    while (true) {
      val now = states.value
      val next =
        if (now.phase == LaunchPhase.Starting) {
          State(now.draft, now.phase, now.attempt, joinWritten(now.incoming, shared))
        } else {
          val draft = now.draft
          State(draft.copy(revision = draft.revision + 1, text = joinWritten(draft.text, shared)), if (draft.sent != null) now.phase else LaunchPhase.Editing)
        }
      if (states.compareAndSet(now, next)) {
        if (next.attempt == null) dirty.trySend(Unit)
        return
      }
    }
  }

  /**
   * Launches [text] only to what [seen], the model the screen drew, shows. The text is kept as the draft either way. When the
   * destination moved after the screen drew it, nothing is sent and the draft says so; while a choice is blocked nothing is sent.
   */
  fun start(seen: NewThreadModel, text: String) {
    while (true) {
      val now = states.value
      if (now.phase == LaunchPhase.Starting) return
      val locked = now.draft.sent
      val draft = if (locked != null) now.draft else NewThreadPresenter.edited(now.draft, seen, text).let { if (it == now.draft) now.draft else it.copy(revision = now.draft.revision + 1) }
      val all = hosts.value
      val startable =
        NewThreadPresenter.hostOf(draft, all)?.let { host ->
          NewThreadPresenter.resolve(draft, all, facts.value[host.id], indexOf(shell(host.id)?.value?.state), filesOf(host.id))
            .takeIf { NewThreadPresenter.canStart(it, locked?.initialMessage?.text ?: draft.text, now.phase) }
            ?.let { host.id to it }
        }
      val next =
        when {
          startable == null -> State(draft, now.phase)
          locked == null && !NewThreadPresenter.shows(seen, startable.second) -> State(draft, LaunchPhase.Failed(LaunchFailure.Changed, null))
          else -> State(draft, LaunchPhase.Starting, Attempt(startable.first))
        }
      if (next.draft === now.draft && next.phase == now.phase) return
      if (!states.compareAndSet(now, next)) continue
      if (next.draft !== now.draft) dirty.trySend(Unit)
      val attempt = next.attempt ?: return
      val resolved = startable?.second ?: return
      scope.launch { launch(attempt, draft, resolved) }
      return
    }
  }

  fun editAgain() = leave { draft -> draft.copy(text = joinWritten(draft.sent?.initialMessage?.text.orEmpty(), draft.text)) }

  fun discard() = leave { draft -> draft.copy(text = "") }

  /**
   * A forgotten host takes its picks, any launch locked to it and any attempt starting on it. The text stays as an
   * editable draft on no host. Returns the draft to store with the host's removal, or null when the draft was not on it.
   */
  fun hostGone(environment: EnvironmentId): StoredLaunchDraft? {
    while (true) {
      val now = states.value
      if (now.draft.environment != environment && now.attempt?.environment != environment) return null
      val next = State(gone(now.draft, now.incoming, fresh = now.attempt != null), LaunchPhase.Editing)
      if (states.compareAndSet(now, next)) {
        dirty.trySend(Unit)
        return next.draft.stored()
      }
    }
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

  private suspend fun launch(attempt: Attempt, draft: Draft, resolved: Resolved) {
    val target = attempt.environment
    val sentBefore = draft.sent != null
    val lane = port(target) ?: return finish(attempt, draft, failed(if (sentBefore) Outcome.Unconfirmed else Outcome.Offline), left = sentBefore)
    val launch = draft.sent ?: lock(attempt, lane, draft, resolved) ?: return
    if (states.value.attempt !== attempt) return
    val outcome = lane.call(LAUNCH_WITH_PROJECTION, launch, sentBefore)
    if (outcome !is Outcome.Ok) {
      val left = draft.sent != null || (outcome !is Outcome.Offline && outcome !is Outcome.NotPermitted)
      return finish(attempt, draft, failed(outcome), left)
    }
    val reply = outcome.value
    val started =
      end(attempt) { now ->
        val current = now.draft
        val next =
          fresh(current).copy(
            revision = current.revision + 1, environment = target, project = ProjectPick.Existing(launch.projectId), model = null, runtime = null, plan = null, workspace = null,
            text = joinWritten(current.text, now.incoming), sent = null,
          )
        State(next, LaunchPhase.Started(ThreadRef(target, reply.threadId)))
      } ?: return
    reply.projection?.let { seedLaunch(target, reply.threadId, it) }
    write(started.draft)
  }

  /** Builds the launch, locks the draft on it and stores exactly that. Null when nothing may be sent. */
  private suspend fun lock(attempt: Attempt, lane: HostPort, draft: Draft, resolved: Resolved): LaunchThread? {
    val projectId =
      when (val project = resolved.project) {
        is ProjectPick.Existing -> project.id
        ProjectPick.Scratch ->
          when (val made = lane.call(PlainRpcs.ensureScratch, Unit)) {
            is Outcome.Ok -> made.value.projectId
            else -> return null.also { finish(attempt, draft, failed(made), left = false) }
          }
        null -> return null.also { finish(attempt, draft, LaunchPhase.Editing, left = false) }
      }
    val built = NewThreadPresenter.launchOf(draft, resolved, projectId) ?: return null.also { finish(attempt, draft, LaunchPhase.Editing, left = false) }
    val locked = draft.copy(environment = attempt.environment, revision = draft.revision + 1, text = "", sent = built)
    end(attempt) { now -> State(locked, LaunchPhase.Starting, attempt, now.incoming) } ?: return null
    val stored =
      try {
        save(locked.stored())
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        onError(failure)
        false
      }
    if (stored) return built
    end(attempt) { now -> State(draft.copy(revision = locked.revision + 1, text = joinWritten(draft.text, now.incoming)), LaunchPhase.Failed(LaunchFailure.NotSaved, null)) }?.let { dirty.trySend(Unit) }
    return null
  }

  /** Ends [attempt] with [phase]. A launch that may have left stays locked; one that did not goes back to [before], the draft as Start found it. */
  private suspend fun finish(attempt: Attempt, before: Draft, phase: LaunchPhase, left: Boolean) {
    val ended =
      end(attempt) { now ->
        val current = now.draft
        if (left || current.sent == null) {
          if (now.incoming.isEmpty()) State(current, phase) else State(current.copy(revision = current.revision + 1, text = joinWritten(current.text, now.incoming)), phase)
        } else {
          State(before.copy(revision = current.revision + 1, text = joinWritten(before.text, now.incoming)), phase)
        }
      } ?: return
    if (ended.draft.revision != before.revision) write(ended.draft)
  }

  private inline fun end(attempt: Attempt, next: (State) -> State): State? {
    while (true) {
      val now = states.value
      if (now.attempt !== attempt) return null
      val state = next(now)
      if (states.compareAndSet(now, state)) return state
    }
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

  private fun gone(draft: Draft, incoming: String, fresh: Boolean): Draft {
    val text = joinWritten(joinWritten(draft.sent?.initialMessage?.text.orEmpty(), draft.text), incoming)
    val next = draft.copy(revision = draft.revision + 1, environment = null, project = null, model = null, workspace = null, text = text, sent = null)
    return if (fresh || draft.sent != null) fresh(next) else next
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

  private fun initial(stored: StoredLaunchDraft?, registered: Set<EnvironmentId>?): State {
    if (stored == null) return State(Draft(0, null, null, null, null, null, null, null, "", ThreadId(newId()), newId(), MessageId(newId()), null), LaunchPhase.Editing)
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
        lastModel = if (stored.lastInstanceId != null && stored.lastModel != null) ModelPick(stored.lastInstanceId, stored.lastModel) else null,
        runtime = stored.runtime?.let { name -> RuntimeMode.entries.firstOrNull { it.name == name } },
        plan = stored.plan,
        workspace = stored.workspace?.let { name -> WorkspaceMode.entries.firstOrNull { it.name == name } },
        text = stored.text,
        threadId = ThreadId(stored.threadId),
        commandId = stored.commandId,
        messageId = MessageId(stored.messageId),
        sent = sent,
      )
    if (draft.environment != null && registered != null && draft.environment !in registered) return State(gone(draft, "", fresh = true), LaunchPhase.Editing)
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
      lastInstanceId = lastModel?.instanceId,
      lastModel = lastModel?.model,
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

  internal companion object {
    private val LAUNCH_WITH_PROJECTION =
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

    /** The launch reply as this build reads it: the thread id, and the thread's first state when the host sent one. */
    fun readLaunched(r: JsonReader): Pair<ThreadId, ThreadState?> = LAUNCH_WITH_PROJECTION.read(r).let { it.threadId to it.projection }
  }
}

@OptIn(ExperimentalAtomicApi::class)
internal class LiveNewThread(private val launcher: Launcher) : NewThreadHandle {
  private val open = AtomicBoolean(true)
  private val models = MutableStateFlow(launcher.present())
  private val following = launcher.follow(models)

  override val model: StateFlow<NewThreadModel> = models.asStateFlow()

  override fun pickHost(environment: EnvironmentId) = change { if (it.environment == environment) it else launcher.holdingShownProject(it.copy(environment = environment, project = null, model = null, workspace = null)) }

  override fun pickProject(pick: ProjectPick) = change { it.copy(environment = models.value.host, project = pick) }

  override fun pickModel(pick: ModelPick) = change { it.copy(environment = models.value.host, model = pick, lastModel = pick) }

  override fun pickRuntime(mode: RuntimeMode) = change { it.copy(environment = it.environment ?: models.value.host, runtime = mode) }

  override fun pickPlan(on: Boolean) = change { it.copy(environment = it.environment ?: models.value.host, plan = on) }

  override fun pickWorkspace(mode: WorkspaceMode) = change { it.copy(environment = it.environment ?: models.value.host, workspace = mode) }

  override fun edit(text: String) = change { draft -> NewThreadPresenter.edited(draft, models.value, text) }

  override fun receive(shared: String) {
    if (!open.load()) return
    launcher.receive(shared)
    sync()
  }

  override fun start(seen: NewThreadModel, text: String) {
    if (!open.load()) return
    launcher.start(seen, text)
    sync()
  }

  override fun editAgain() {
    if (!open.load()) return
    launcher.editAgain()
    sync()
  }

  override fun discard() {
    if (!open.load()) return
    launcher.discard()
    sync()
  }

  override fun close() {
    if (open.exchange(false)) following.cancel()
  }

  private fun change(block: (Draft) -> Draft) {
    if (!open.load()) return
    launcher.change(block)
    sync()
  }

  /** Shows the draft as it is now at once, never over a newer model the follower already showed. */
  private fun sync() {
    while (true) {
      val shown = models.value
      val now = launcher.state.value
      val model = launcher.present(now)
      if (launcher.state.value === now && models.compareAndSet(shown, model)) return
    }
  }
}

internal class EndedNewThread : NewThreadHandle {
  override val model: StateFlow<NewThreadModel> =
    MutableStateFlow(
      NewThreadModel(
        hosts = emptyList(), host = null, projects = emptyList(), project = null, providers = emptyList(), model = null, runtimes = emptyList(), runtime = RuntimeMode.FullAccess,
        canPlan = false, plan = false, workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.Local, text = "", kept = "", locked = false, phase = LaunchPhase.Editing,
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

  override fun receive(shared: String) = Unit

  override fun start(seen: NewThreadModel, text: String) = Unit

  override fun editAgain() = Unit

  override fun discard() = Unit

  override fun close() = Unit
}
