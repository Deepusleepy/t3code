package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.LaunchImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.ReadProjectFile
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.LaunchClaim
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class FileAnswer {
  Reading, Local, Worktree, Failed;

  val settled: Boolean
    get() = this == Local || this == Worktree
}

internal class FileRead(val root: String, val visit: Int, val sessionEnd: Job, val answer: FileAnswer)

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
  private val save: suspend (StoredLaunchDraft, LaunchClaim?, clears: Boolean) -> Boolean,
  private val port: (EnvironmentId) -> HostPort?,
  private val hosts: StateFlow<List<EnvironmentModel>>,
  private val facts: StateFlow<Map<EnvironmentId, HostFacts>>,
  private val shell: (EnvironmentId) -> StateFlow<ShellView>?,
  private val newId: () -> String,
  private val saveDelayMs: Long,
  private val onError: (Throwable) -> Unit,
  val images: LaunchImages = LaunchImages.None,
  private val seedLaunch: (EnvironmentId, ThreadId, ThreadState) -> Unit = { _, _, _ -> },
) {
  /** One tap of Start, bound to the host it launches on and the draft images the screen showed. Only its own replies may settle the draft. */
  class Attempt(val environment: EnvironmentId, val images: List<String>)

  /** A tap of Start on [screen] while the draft's images were still being read, with the model and text it showed. */
  class Tap(val screen: Any, val seen: NewThreadModel, val text: String)

  /**
   * [attempt] is set exactly while [phase] is Starting. [incoming] is text shared while [phase] holds the draft, added to it when
   * that ends. [tap] is carried out or answered once the draft's images are read, and any change to the draft before that drops it.
   */
  class State(val draft: Draft, val phase: LaunchPhase, val attempt: Attempt? = null, val incoming: String = "", val tap: Tap? = null)

  private val states = MutableStateFlow(initial(stored, registered))
  private val dirty = Channel<Unit>(Channel.CONFLATED)

  private val files = MutableStateFlow<Map<EnvironmentId, Map<ProjectId, FileRead>>>(emptyMap())

  /** Counts what makes a project's t3.json worth reading again: the draft opening, and the user picking a project whose read failed. */
  private val visits = MutableStateFlow(0)
  @Volatile private var cachedIndex: Pair<ShellState, ShellIndex>? = null

  /** A started launch whose images the store has not moved to its first message yet. Every save carries it until one lands. */
  @Volatile private var claim: LaunchClaim? = null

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
    scope.launch {
      combine(states.map(::isOpen).distinctUntilChanged(), images.kept.map { it.images.isNotEmpty() }.distinctUntilChanged()) { open, kept -> open && kept }
        .collect { join -> if (join) images.unkeep() }
    }
    scope.launch {
      states.map { it.tap }.distinctUntilChanged().collectLatest { tap ->
        if (tap != null) combine(images.tray, images.kept) { shown, kept -> reading(shown, kept) }.first { !it }.also { answer(tap) }
      }
    }
  }

  private fun isOpen(state: State): Boolean = !state.phase.holdsDraft && state.draft.sent == null

  private fun reading(shown: HeldImages, kept: HeldImages): Boolean = shown.stored == StoredRead.Reading || kept.stored == StoredRead.Reading

  /** The images [tap] waited for are read, or could not be: starts only what it showed, and otherwise says why not. */
  private fun answer(tap: Tap) {
    val shown = images.tray.value
    val kept = images.kept.value
    val drawn = tap.seen.images.mapTo(HashSet()) { it.id }
    val failure =
      when {
        shown.stored == StoredRead.Failed || kept.stored == StoredRead.Failed -> LaunchFailure.ImagesUnread
        shown.images.any { it.id !in drawn } || shown.preparing > 0 || kept.images.isNotEmpty() || kept.preparing > 0 -> LaunchFailure.ImagesFound
        else -> return start(tap.screen, tap.seen, tap.text, tap)
      }
    val now = states.value
    if (now.tap === tap) states.compareAndSet(now, State(now.draft, LaunchPhase.Failed(failure, null)))
  }

  /** [screen] closed. A tap it was waiting on goes with it. */
  fun closed(screen: Any) = dropTap { it.screen === screen }

  private inline fun dropTap(which: (Tap) -> Boolean) {
    while (true) {
      val now = states.value
      if (now.tap == null || !which(now.tap) || states.compareAndSet(now, State(now.draft, now.phase))) return
    }
  }

  fun open(): NewThreadHandle {
    visits.update { it + 1 }
    images.retry()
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
    return NewThreadPresenter.present(now.draft, now.phase, now.incoming, all, host?.let { facts.value[it.id] }, indexOf(host?.let { shell(it.id)?.value?.state }), images.tray.value, images.kept.value, filesOf(host?.id))
  }

  private fun filesOf(environment: EnvironmentId?): Map<ProjectId, FileRead> = environment?.let { files.value[it] }.orEmpty()

  private fun CoroutineScope.readFile(file: FileRequest) {
    val (environment, project, root, session, visit) = file
    val lane = port(environment) ?: return
    val request: FileRead
    while (true) {
      val all = files.value
      val held = all[environment].orEmpty()
      val previous = held[project]?.takeIf { it.root == root }
      if (previous?.visit == visit && previous.sessionEnd === session.ended) return
      if (session.ended.isCompleted || lane.sessions.value !== session || visit != visits.value) return
      val next = FileRead(root, visit, session.ended, previous?.answer?.takeIf { it.settled } ?: FileAnswer.Reading)
      if (files.compareAndSet(all, all + (environment to (held + (project to next))))) {
        request = next
        break
      }
    }
    launch {
      val read = lane.callOn(session, PlainRpcs.readProjectFile, ReadProjectFile(cwd = root, relativePath = PROJECT_FILE, allowMissing = true))
      val answer = if (read is Outcome.Ok) workspaceAskedBy(read.value) else FileAnswer.Failed
      if (answer == request.answer || (request.answer.settled && !answer.settled)) return@launch
      files.update { all ->
        val held = all[environment] ?: return@update all
        if (held[project] !== request || visit != visits.value || lane.sessions.value !== session || session.ended.isCompleted) return@update all
        all + (environment to (held + (project to FileRead(root, visit, session.ended, answer))))
      }
    }
  }

  private class HostShell(val environment: EnvironmentId?, val state: ShellState?, val session: SessionPort?)

  private data class FileRequest(val environment: EnvironmentId, val project: ProjectId, val root: String, val session: SessionPort, val visit: Int)

  fun follow(target: MutableStateFlow<NewThreadModel>): Job =
    scope.launch {
      val selected = combine(states.distinctUntilChangedBy { it.draft.environment to it.draft.needsHost }, hosts) { now, all ->
        val id = NewThreadPresenter.hostOf(now.draft, all)?.id
        Triple(id, id?.let(shell), id?.let(port)?.sessions)
      }.distinctUntilChanged()
      val shells = selected.flatMapLatest { (id, views, sessions) ->
        combine(views ?: flowOf(null), sessions ?: flowOf(null)) { view, session -> HostShell(id, view?.state, session) }
      }.distinctUntilChanged { a, b -> a.environment == b.environment && a.state === b.state && a.session === b.session }
      val pictures = combine(images.tray, images.kept) { shown, kept -> shown to kept }
      val extras = combine(files, visits, pictures, ::Triple)
      combine(states, hosts, facts, shells, extras) { now, all, known, held, (read, visit, shown) ->
        val host = NewThreadPresenter.hostOf(now.draft, all)
        if (host?.id != held.environment || states.value !== now) return@combine null
        val hostFacts = host?.let { known[it.id] }
        val resolved = NewThreadPresenter.resolve(now.draft, all, hostFacts, indexOf(held.state), host?.let { read[it.id] }.orEmpty())
        val model = NewThreadPresenter.show(now.draft, now.phase, now.incoming, all, hostFacts, resolved, shown.first, shown.second)
        if (states.value !== now) return@combine null
        target.value = model
        val project = resolved.project as? ProjectPick.Existing
        if (host == null || project == null || resolved.fileRoot == null || held.session == null) null
        else FileRequest(host.id, project.id, resolved.fileRoot, held.session, visit)
      }.distinctUntilChanged().collect { request ->
        if (request != null) readFile(request)
      }
    }

  /** Reads the t3.json of [pick] again when the last read of it failed. A good answer stands. */
  fun readAgain(environment: EnvironmentId?, pick: ProjectPick) {
    val project = (pick as? ProjectPick.Existing)?.id ?: return
    if (filesOf(environment)[project]?.answer == FileAnswer.Failed) visits.update { it + 1 }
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
      if (now.phase.holdsDraft || now.draft.sent != null) return
      val next = block(now.draft) ?: return
      if (next == now.draft) return
      if (states.compareAndSet(now, State(next.copy(revision = now.draft.revision + 1), edited(now)))) break
    }
    dirty.trySend(Unit)
  }

  /** The phase of an unlocked draft that just changed. A tap still waiting to start it as it was starts nothing. */
  private fun edited(now: State): LaunchPhase = if (now.tap == null) LaunchPhase.Editing else LaunchPhase.Failed(LaunchFailure.Changed, null)

  /** Adds [shared] to the text the user writes next. While a launch is out or locked, it waits beside that launch and is never sent with it. */
  fun receive(shared: String) {
    if (shared.isEmpty()) return
    while (true) {
      val now = states.value
      val next =
        if (now.phase.holdsDraft) {
          State(now.draft, now.phase, now.attempt, joinWritten(now.incoming, shared))
        } else {
          val draft = now.draft
          State(draft.copy(revision = draft.revision + 1, text = joinWritten(draft.text, shared)), if (draft.sent != null) now.phase else edited(now))
        }
      if (states.compareAndSet(now, next)) {
        if (!next.phase.holdsDraft) dirty.trySend(Unit)
        return
      }
    }
  }

  /**
   * Launches [text] and the images [seen], the model the screen drew, shows, only to what it shows. The text is kept as the draft
   * either way, and an image that arrived after the draw stays for the next draft. When the destination moved after the screen
   * drew it, nothing is sent and the draft says so; while a choice is blocked nothing is sent. When only the draft's images still
   * being read hold it, the tap waits for them. [waited] is a tap that did.
   */
  fun start(screen: Any, seen: NewThreadModel, text: String, waited: Tap? = null) {
    while (true) {
      val now = states.value
      if (now.phase.holdsDraft || (waited != null && now.tap !== waited)) return
      val locked = now.draft.sent
      val draft = if (locked != null) now.draft else NewThreadPresenter.edited(now.draft, seen, text).let { if (it == now.draft) now.draft else it.copy(revision = now.draft.revision + 1) }
      val all = hosts.value
      val held = images.tray.value
      val drawn = seen.images.mapTo(HashSet()) { it.id }
      val shown = held.images.filter { it.id in drawn }
      val kept = images.kept.value
      val waits = locked == null && reading(held, kept)
      val lostSinceTap = waited != null && shown.map { it.id } != seen.images.map { it.id }
      val startable =
        NewThreadPresenter.hostOf(draft, all)?.let { host ->
          val known = facts.value[host.id]
          NewThreadPresenter.resolve(draft, all, known, indexOf(shell(host.id)?.value?.state), filesOf(host.id))
            .takeIf { NewThreadPresenter.canStart(draft, it, held.copy(images = shown, stored = StoredRead.Done), kept.copy(stored = StoredRead.Done), known, now.phase) }
            ?.let { host.id to it }
        }
      val next =
        when {
          lostSinceTap -> State(draft, LaunchPhase.Failed(LaunchFailure.Changed, null))
          startable == null -> State(draft, if (waited == null) now.phase else LaunchPhase.Failed(LaunchFailure.Changed, null))
          locked == null && !NewThreadPresenter.shows(seen, startable.second) -> State(draft, LaunchPhase.Failed(LaunchFailure.Changed, null))
          waits -> State(draft, LaunchPhase.Editing, tap = Tap(screen, seen, text))
          else -> State(draft, LaunchPhase.Starting, Attempt(startable.first, if (locked == null) shown.map { it.id } else emptyList()))
        }
      if (next.draft === now.draft && next.phase == now.phase && next.tap === now.tap) return
      if (!states.compareAndSet(now, next)) continue
      if (next.draft !== now.draft) dirty.trySend(Unit)
      val attempt = next.attempt ?: return
      val resolved = startable?.second ?: return
      scope.launch { launch(attempt, draft, resolved) }
      return
    }
  }

  fun editAgain() {
    while (true) {
      val now = states.value
      if (now.phase.holdsDraft) return
      val text = joinWritten(now.draft.sent?.initialMessage?.text.orEmpty(), now.draft.text)
      if (states.compareAndSet(now, State(fresh(now.draft).copy(revision = now.draft.revision + 1, text = text, sent = null), LaunchPhase.Editing))) break
    }
    dirty.trySend(Unit)
    images.reopened()
  }

  /** Clears the draft with its images, stored at once and as one, so nothing of it can reach the next draft. When that fails all of it stays and says so. */
  fun discard() {
    while (true) {
      val now = states.value
      if (now.phase.holdsDraft) return
      if (states.compareAndSet(now, State(now.draft, LaunchPhase.Clearing))) break
    }
    images.clearing()
    scope.launch {
      val draft = states.value.draft
      val moving = claim
      val cleared = images.clear { store(emptied(draft), moving, clears = true) != null }
      if (cleared) moved(moving)
      while (true) {
        val now = states.value
        if (now.phase != LaunchPhase.Clearing) return@launch
        val next = if (cleared) emptied(now.draft).copy(needsHost = now.draft.needsHost && now.incoming.isNotBlank()) else now.draft.copy(revision = now.draft.revision + 1)
        val text = joinWritten(next.text, now.incoming)
        if (states.compareAndSet(now, State(next.copy(text = text), if (cleared) LaunchPhase.Editing else LaunchPhase.Failed(LaunchFailure.NotCleared, null)))) break
      }
      dirty.trySend(Unit)
    }
  }

  private fun emptied(draft: Draft): Draft = fresh(draft).copy(revision = draft.revision + 1, text = "", sent = null, needsHost = false)

  /** Whether the draft's images may change now: not while a launch is out or locked. */
  val imagesOpen: Boolean
    get() = isOpen(states.value)

  /** The draft of [before] with its host forgotten, to store in the commit that forgets the host. */
  class Leaving(val before: State, val after: State, val stored: StoredLaunchDraft)

  /**
   * Pins a draft that holds work to [environment] while it still shows that host. A host about to be forgotten goes offline
   * first, and an unpinned draft would follow another host that is online.
   */
  fun stay(environment: EnvironmentId) {
    while (true) {
      val now = states.value
      if (now.draft.environment != null || NewThreadPresenter.hostOf(now.draft, hosts.value)?.id != environment) return
      if (now.draft.text.isBlank() && now.incoming.isBlank() && !holdsImages()) return
      if (states.compareAndSet(now, State(now.draft.copy(revision = now.draft.revision + 1, environment = environment), now.phase, now.attempt, now.incoming, now.tap))) break
    }
    dirty.trySend(Unit)
  }

  private fun holdsImages(): Boolean = listOf(images.tray.value, images.kept.value).any { it.images.isNotEmpty() || it.preparing > 0 }

  /** What [hostGone] would make of the draft now, or null when the draft was not on [environment] while the hosts were as in [seen]. Changes nothing. */
  fun leaving(environment: EnvironmentId, holdsImages: Boolean = false, seen: List<EnvironmentModel> = hosts.value): Leaving? {
    val now = states.value
    val next = without(now, environment, holdsImages, seen) ?: return null
    return Leaving(now, next, next.draft.stored())
  }

  /**
   * A forgotten host takes every pick made on it, any launch locked to it and any attempt starting on it. Text and images
   * stay as an editable draft that waits for the user to pick another host. [leaving] is what was stored with the removal.
   */
  fun hostGone(environment: EnvironmentId, holdsImages: Boolean = false, leaving: Leaving? = null, seen: List<EnvironmentModel> = hosts.value) {
    files.update { it - environment }
    while (true) {
      val now = states.value
      val next = if (leaving != null && now === leaving.before) leaving.after else without(now, environment, holdsImages, seen) ?: return
      if (states.compareAndSet(now, next)) {
        dirty.trySend(Unit)
        return
      }
    }
  }

  private fun without(now: State, environment: EnvironmentId, holdsImages: Boolean, seen: List<EnvironmentModel>): State? {
    val draft = now.draft
    val held = draft.environment == environment || now.attempt?.environment == environment
    if (!held && (draft.environment != null || NewThreadPresenter.hostOf(draft, seen)?.id != environment)) return null
    val clearing = now.phase == LaunchPhase.Clearing
    val next = gone(draft, if (clearing) "" else now.incoming, fresh = now.attempt != null, holdsImages || holdsImages())
    if (!held && !next.needsHost) return null
    return if (clearing) State(next, now.phase, incoming = now.incoming) else State(next, LaunchPhase.Editing)
  }

  fun flush() {
    scope.launch { write(states.value.draft) }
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
    val before = states.value
    if (before.attempt !== attempt) return
    val next =
      fresh(before.draft).copy(
        revision = before.draft.revision + 1, environment = target, project = ProjectPick.Existing(launch.projectId), model = null, runtime = null, plan = null, workspace = null,
        text = joinWritten(before.draft.text, before.incoming), sent = null,
      )
    val made = claimOf(target, launch)
    claim = made
    made?.let { images.sent(it, attempt.images) }
    val stored = write(next)
    if (states.value.attempt !== attempt) return
    when (val projection = reply.projection) {
      is Projection.Read -> paintFirst(target, reply.threadId, projection.state)
      is Projection.Unreadable -> onError(projection.failure)
      null -> Unit
    }
    val started =
      end(attempt) { now ->
        State(if (now.incoming == before.incoming) next else next.copy(text = joinWritten(now.draft.text, now.incoming)), LaunchPhase.Started(ThreadRef(target, reply.threadId)))
      } ?: return
    if (!stored || started.draft !== next) dirty.trySend(Unit)
  }

  private fun paintFirst(target: EnvironmentId, thread: ThreadId, state: ThreadState) {
    try {
      seedLaunch(target, thread, state)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun claimOf(target: EnvironmentId, launch: LaunchThread): LaunchClaim? {
    val first = launch.initialMessage ?: return null
    val messageId = first.messageId ?: return null
    val uploads = CommandWire.attachmentList(first.attachments).map { it.id }
    return if (uploads.isEmpty()) null else LaunchClaim(target, messageId.value, uploads)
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
    val attachments =
      when (val uploaded = images.upload(attempt.environment, attempt.images)) {
        is UploadOutcome.Uploaded -> uploaded.refs.values.toList()
        UploadOutcome.Later -> return null.also { finish(attempt, draft, LaunchPhase.Failed(LaunchFailure.ImagesNotUploaded, null), left = false) }
        is UploadOutcome.Refused -> return null.also { finish(attempt, draft, LaunchPhase.Failed(LaunchFailure.ImageRefused, uploaded.reason), left = false) }
      }
    if (states.value.attempt !== attempt) return null
    val currentShell = shell(attempt.environment)?.value?.state
    if (resolved.project is ProjectPick.Existing && currentShell?.projects?.get(projectId.value)?.archivedAt?.isPresent == true) {
      finish(attempt, draft, LaunchPhase.Failed(LaunchFailure.Changed, null), left = false)
      return null
    }
    val built = NewThreadPresenter.launchOf(draft, resolved, projectId, attachments) ?: return null.also { finish(attempt, draft, LaunchPhase.Editing, left = false) }
    val locked = draft.copy(environment = attempt.environment, revision = draft.revision + 1, text = "", sent = built)
    end(attempt) { now -> State(locked, LaunchPhase.Starting, attempt, now.incoming) } ?: return null
    if (write(locked)) return built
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

  private fun gone(draft: Draft, incoming: String, fresh: Boolean, holdsImages: Boolean): Draft {
    val text = joinWritten(joinWritten(draft.sent?.initialMessage?.text.orEmpty(), draft.text), incoming)
    val next = draft.copy(revision = draft.revision + 1, environment = null, project = null, model = null, lastModel = null, runtime = null, plan = null, workspace = null, text = text, sent = null, needsHost = text.isNotBlank() || holdsImages)
    return if (fresh || draft.sent != null) fresh(next) else next
  }

  private fun fresh(draft: Draft): Draft = draft.copy(threadId = ThreadId(newId()), commandId = newId(), messageId = MessageId(newId()))

  private suspend fun write(draft: Draft): Boolean {
    val moving = claim
    val stored = store(draft, moving) ?: return false
    moved(moving)
    return stored
  }

  /** Whether [draft] is what is stored now, or null when the store failed and changed nothing. */
  private suspend fun store(draft: Draft, moving: LaunchClaim?, clears: Boolean = false): Boolean? =
    try {
      save(draft.stored(), moving, clears)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      null
    }

  private suspend fun moved(claimed: LaunchClaim?) {
    if (claimed == null) return
    if (claim === claimed) claim = null
    images.claimed()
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
        needsHost = stored.needsHost,
      )
    if (draft.environment != null && registered != null && draft.environment !in registered) return State(gone(draft, "", fresh = true, holdsImages = true), LaunchPhase.Editing)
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
      needsHost = environment == null && needsHost,
    )

  private sealed interface Projection {
    class Read(val state: ThreadState) : Projection

    class Unreadable(val failure: RuntimeException) : Projection
  }

  private class LaunchedReply(val threadId: ThreadId, val projection: Projection?)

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
            try {
              Projection.Read(ThreadStreamCodec(id).decodeProjection(r.text, projStart, projEnd, sequence?.let(::Seq) ?: Seq.None))
            } catch (failure: RuntimeException) {
              Projection.Unreadable(failure)
            }
          } else {
            null
          }
        LaunchedReply(id, projection)
      }

    /** The launch reply as this build reads it: the thread id, and the thread's first state when the host sent one. */
    fun readLaunched(r: JsonReader): Pair<ThreadId, ThreadState?> = LAUNCH_WITH_PROJECTION.read(r).let { it.threadId to (it.projection as? Projection.Read)?.state }
  }
}

@OptIn(ExperimentalAtomicApi::class)
internal class LiveNewThread(private val launcher: Launcher) : NewThreadHandle {
  private val open = AtomicBoolean(true)
  private val models = MutableStateFlow(launcher.present())
  private val following = launcher.follow(models)

  override val model: StateFlow<NewThreadModel> = models.asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> =
    if (open.load()) launcher.images.take(images) { launcher.imagesOpen } else CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) {
    if (open.load()) launcher.images.detach(id) { launcher.imagesOpen }
  }

  override fun retryImages() {
    if (open.load()) launcher.images.retry()
  }

  override fun pickHost(environment: EnvironmentId) = change { if (it.environment == environment) it else launcher.holdingShownProject(it.copy(environment = environment, project = null, model = null, workspace = null)) }

  override fun pickProject(pick: ProjectPick) {
    change { it.copy(environment = models.value.host, project = pick) }
    if (open.load()) launcher.readAgain(models.value.host, pick)
  }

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
    launcher.start(this, seen, text)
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
    if (!open.exchange(false)) return
    following.cancel()
    launcher.closed(this)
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
        canPlan = false, plan = false, workspaces = listOf(WorkspaceMode.Local), workspace = WorkspaceMode.Local, workspaceDefault = WorkspaceDefault.Settled, text = "", images = emptyList(), preparing = 0, takesImages = false, imagesUnread = false, kept = "",
        keptImages = 0, locked = false,
        phase = LaunchPhase.Editing,
        blockers = setOf(StartBlocker.NoHost), factsLive = false,
      )
    ).asStateFlow()

  override fun attach(images: List<ImageSource>): Deferred<Intake> = CompletableDeferred(Intake.nowhere(images.size))

  override fun detach(id: String) = Unit

  override fun retryImages() = Unit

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
