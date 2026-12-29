package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LaunchImages
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.facts.runtimeMode
import dev.deepu.fast.core.lane.wire.ModeLimitsQuery
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.LaunchClaim
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One new thread from its first letter until its host lists it. The draft is its own launch: its ids are minted once and kept
 * until the host made the thread or the user left them behind, and the launch is stored before it is sent, so every retry, in
 * this process or the next, is the same launch on the same host. Whatever arrives while it is out belongs to another draft.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
internal class LaunchDraft(val id: String, first: State, private val storedImages: Int, stored: Boolean, private val launcher: Launcher, parent: CoroutineScope) {
  /** One tap of Start, bound to the host it launches on and the draft images the screen showed. Only its own replies may settle the draft. */
  class Attempt(val environment: EnvironmentId, val images: List<String>)

  /** A tap of Start on [screen], with the model and text it showed. */
  class Tap(val screen: Any, val seen: NewThreadModel, val text: String)

  /**
   * [attempt] is set exactly while [phase] is Starting. [tap] is carried out or answered once the draft's images are read, and
   * any change to the draft before that drops it. [asked] is the tap that began the last attempt, for a Retry that shows no more
   * than the draft's row; it goes with any change too. [arrived] is shared text the open field does not show yet. [screen] is the
   * one place the draft is open in. [shares] are the shares it took. [thrown] can be taken back until the draft is [gone].
   */
  class State(
    val draft: Draft,
    val phase: LaunchPhase,
    val attempt: Attempt? = null,
    val tap: Tap? = null,
    val asked: Tap? = null,
    val arrived: String = "",
    val screen: Any? = null,
    val shares: Set<String> = emptySet(),
    val thrown: Boolean = false,
    val gone: Boolean = false,
  ) {
    val isOpen: Boolean
      get() = !phase.holdsDraft && draft.sent == null && draft.unread == null && !thrown && !gone

    val text: String
      get() = joinWritten(draft.text, arrived)

    fun to(
      draft: Draft = this.draft,
      phase: LaunchPhase = this.phase,
      attempt: Attempt? = null,
      tap: Tap? = null,
      asked: Tap? = this.asked,
      arrived: String = this.arrived,
      screen: Any? = this.screen,
      shares: Set<String> = this.shares,
      thrown: Boolean = this.thrown,
      gone: Boolean = this.gone,
    ) = State(draft, phase, attempt, tap, asked, arrived, screen, shares, thrown, gone)

    fun savesAs(other: State): Boolean = draft === other.draft && arrived == other.arrived && thrown == other.thrown && gone == other.gone && (phase is LaunchPhase.Started) == (other.phase is LaunchPhase.Started)
  }

  private val job = Job(parent.coroutineContext[Job])
  private val scope = CoroutineScope(parent.coroutineContext + job)
  private val states = MutableStateFlow(first)
  private val shownImages = MutableStateFlow<LaunchImages?>(null)
  private val saveFailed = MutableStateFlow(false)
  private val saving = Mutex()
  private class Catalog(val discovery: HostFacts, val demand: HostFacts)
  @Volatile private var catalog: Catalog? = null

  fun catalog(facts: HostFacts) {
    val discovery = launcher.facts.value[facts.environment] ?: return
    if (facts.confirmedSession != null && facts.confirmedSession === discovery.confirmedSession) catalog = Catalog(discovery, facts)
  }

  private fun effective(facts: HostFacts?): HostFacts? {
    val held = catalog ?: return facts
    val base = held.discovery
    if (facts == null || base.confirmedSession !== facts.confirmedSession || !facts.live || base.environment != facts.environment ||
      base.defaults != facts.defaults || base.projectDefaults != facts.projectDefaults || base.maxRuntime != facts.maxRuntime || base.providers != facts.providers) return facts
    return held.demand
  }

  private class IndexSlot(val shell: ShellState? = null, val index: ShellIndex? = null)
  private val cachedIndex = MutableStateFlow(IndexSlot())

  private fun indexOf(shell: ShellState?): ShellIndex? {
    if (shell == null) return null
    val previous = cachedIndex.value
    if (previous.shell === shell) return previous.index
    val now = states.value
    val index = ShellIndex.of(shell)
    if (now.screen != null && states.value === now) cachedIndex.compareAndSet(previous, IndexSlot(shell, index))
    return index
  }

  private var saved: State? = first.takeIf { stored }
  private var handedOver = false

  /** Picks and shares of images on their way in, counted from the moment they were handed over. */
  private val taking = AtomicInt(0)

  @Volatile private var removing: Job? = null

  private val images: LaunchImages by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { launcher.imagesOf(id).also { shownImages.value = it } }

  val state: StateFlow<State> = states.asStateFlow()

  private val imageCounts: Flow<Int> = shownImages.flatMapLatest { shown -> shown?.tray?.map(::countOf) ?: flowOf(storedImages) }.distinctUntilChanged()

  /** What the draft's row says, or null while a screen shows the draft itself, it is empty, or it was thrown away. */
  val listing: Flow<Listing?> = combine(states, imageCounts, saveFailed, ::listed).distinctUntilChanged()

  val listedNow: Listing?
    get() = listed(states.value, imageCount, saveFailed.value)

  init {
    scope.launch {
      states.map { it.tap }.distinctUntilChanged().collectLatest { tap ->
        if (tap != null) images.tray.first { it.stored != StoredRead.Reading }.also { answer(tap, it) }
      }
    }
    scope.launch { states.map(::expected).distinctUntilChanged().collectLatest { thread -> if (thread != null) settleOnceListed(thread) } }
  }

  private inline fun move(next: (State) -> State?): State? {
    while (true) {
      val now = states.value
      val state = next(now) ?: return null
      if (states.compareAndSet(now, state)) return state
    }
  }

  private fun countOf(held: HeldImages): Int = if (held.stored == StoredRead.Done) held.images.size + held.preparing else maxOf(storedImages, held.images.size + held.preparing)

  val imageCount: Int
    get() = shownImages.value?.tray?.value?.let(::countOf) ?: storedImages

  private fun holdsWork(now: State = states.value): Boolean = now.draft.sent != null || now.draft.unread != null || now.text.isNotBlank() || imageCount > 0 || taking.load() > 0

  /** Whether the store keeps the draft: what it holds, and what the user chose for it before writing anything. */
  private fun isKept(now: State): Boolean = !now.gone && now.phase !is LaunchPhase.Started && (holdsWork(now) || now.draft.hasPicks)

  private fun listed(now: State, count: Int, unsaved: Boolean): Listing? {
    val draft = now.draft
    if (now.gone || now.thrown || (now.screen != null && !now.phase.holdsDraft)) return null
    if (draft.sent == null && draft.unread == null && now.text.isBlank() && count == 0) return null
    return Listing(id, NewThreadPresenter.lineOf(now.text), count, draft.environment, draft.project, now.phase, draft.sent != null, draft.unread?.let { now.text }, unsaved, draft.touchedAtMs)
  }

  /** Keeps [target] what [screen] shows. */
  fun follow(target: MutableStateFlow<NewThreadModel>, screen: Any): Job =
    scope.launch {
      val hosts = launcher.hosts
      val selected = combine(states.distinctUntilChangedBy { it.draft.environment to it.draft.needsHost }, hosts) { now, all ->
        val id = NewThreadPresenter.hostOf(now.draft, all)?.id
        Triple(id, id?.let(launcher.shellOf), id?.let(launcher.port)?.sessions)
      }.distinctUntilChanged()
      val shells = selected.flatMapLatest { (id, views, sessions) ->
        combine(views ?: flowOf(null), sessions ?: flowOf(null)) { view, session -> HostShell(id, view?.state, session) }
      }.distinctUntilChanged { a, b -> a.environment == b.environment && a.state === b.state && a.session === b.session }
      val extras = combine(launcher.files.all, launcher.branches.all, launcher.visits, images.tray, saveFailed) { files, branches, visit, tray, unsaved -> Extras(files, branches, visit, tray, unsaved) }
      combine(states, hosts, launcher.facts, shells, extras) { now, all, known, held, extra ->
        val host = NewThreadPresenter.hostOf(now.draft, all)
        if (host?.id != held.environment || states.value !== now) return@combine null
        val hostFacts = effective(host?.let { known[it.id] })
        val resolved = NewThreadPresenter.resolve(now.draft, all, hostFacts, indexOf(held.state), host?.let { extra.files[it.id] }.orEmpty(), host?.let { extra.branches[it.id] }.orEmpty(), held.session?.ended)
        val model = NewThreadPresenter.show(now, all, hostFacts, resolved, extra.tray, extra.unsaved, screen)
        if (states.value !== now) return@combine null
        target.value = model
        val project = resolved.project as? ProjectPick.Existing
        if (host == null || project == null || resolved.root == null || held.session == null) null
        else ProjectRequest(host.id, project.id, resolved.root, held.session, extra.visit, resolved.asksFile)
      }.distinctUntilChanged().collect { request ->
        if (request == null) return@collect
        launcher.branches.read(request)
        if (request.asksFile) launcher.files.read(request)
      }
    }

  private class HostShell(val environment: EnvironmentId?, val state: ShellState?, val session: SessionPort?)

  private class Extras(val files: Map<EnvironmentId, Map<ProjectId, ProjectRead<FileAnswer>>>, val branches: Map<EnvironmentId, Map<ProjectId, ProjectRead<BranchAnswer>>>, val visit: Int, val tray: HeldImages, val unsaved: Boolean)

  private fun resolve(draft: Draft): Resolved {
    val host = NewThreadPresenter.hostOf(draft, launcher.hosts.value)?.id
    return NewThreadPresenter.resolve(draft, launcher.hosts.value, factsOf(host), indexOf(host?.let { launcher.shellOf(it)?.value?.state }), launcher.files.of(host), launcher.branches.of(host), host?.let(launcher.port)?.sessions?.value?.ended)
  }

  private fun factsOf(host: EnvironmentId?): HostFacts? = effective(host?.let { launcher.facts.value[it] })

  /** The model of [now] on [screen], from memory only. */
  fun present(now: State = states.value, screen: Any? = now.screen): NewThreadModel {
    val resolved = resolve(now.draft)
    return NewThreadPresenter.show(now, launcher.hosts.value, factsOf(resolved.host?.id), resolved, images.tray.value, saveFailed.value, screen)
  }

  /** [screen] opened the draft, which leaves any other screen that had it. False when it is gone and that screen needs another. */
  fun opened(screen: Any): Boolean {
    move { now -> if (now.gone) null else now.to(attempt = now.attempt, tap = now.tap?.takeIf { it.screen === this }, screen = screen, thrown = false) } ?: return false
    images.retry()
    return true
  }

  /**
   * [screen] closed. A tap it was waiting on goes with it, and shared text its field never took is the draft's now. [left] says
   * the user left it there, so what they only chose for a thread they never wrote goes too.
   */
  fun closed(screen: Any, left: Boolean) {
    move { now ->
      if (now.screen !== screen) return
      now.to(if (now.arrived.isEmpty()) now.draft else now.draft.copy(text = now.text), attempt = now.attempt, arrived = "", screen = null)
    }
    cachedIndex.value = IndexSlot()
    if (!states.value.phase.holdsDraft) catalog = null
    launcher.scope.launch { if (!endIfEmpty(left)) persist() }
  }

  /** Ends a draft no screen shows that holds nothing, and with [picksToo] one that holds only picks. */
  suspend fun endIfEmpty(picksToo: Boolean): Boolean {
    move { now -> if (now.gone || now.screen != null || now.phase.holdsDraft || holdsWork(now) || (now.draft.hasPicks && !picksToo)) null else now.to(gone = true) } ?: return false
    persist()
    over()
    return true
  }

  private fun over() {
    launcher.remove(this)
    shownImages.value?.close()
    job.cancel()
  }

  /** The draft with the host and project it shows held, once it holds something, so nothing but the user moves it. */
  fun placed(draft: Draft): Draft {
    if (draft.needsHost || (draft.environment != null && draft.project != null)) return draft
    val resolved = resolve(draft)
    return draft.copy(environment = resolved.host?.id ?: draft.environment, project = draft.project ?: resolved.project)
  }

  /** [draft] with the project it shows held when it has work in it. */
  fun holdingShownProject(draft: Draft): Draft = if (draft.project == null && holdsWork()) placed(draft) else draft

  fun change(block: (Draft) -> Draft) {
    move { now ->
      if (!now.isOpen) return
      val next = block(now.draft)
      if (next == now.draft) return
      now.to(touched(next), edited(now), asked = null)
    }
    launcher.dirty()
  }

  /** A changed draft is another thread than the one a host refused, so it never answers to what that host may have made. */
  private fun touched(draft: Draft): Draft = (if (draft.tried) launcher.fresh(draft) else draft).copy(touchedAtMs = launcher.nowMs())

  /** The phase of an open draft that just changed. A tap still waiting to start it as it was starts nothing. */
  private fun edited(now: State): LaunchPhase = if (now.tap == null) LaunchPhase.Editing else LaunchPhase.Failed(LaunchFailure.Changed, null)

  /** Adds the text [shared] by the share [id] after the draft's own. False when the draft can take nothing now. */
  fun receive(id: String, shared: String): Boolean {
    move { now ->
      if (!now.isOpen) return false
      val draft = placed(touched(now.draft))
      if (now.screen != null) now.to(draft, edited(now), asked = null, arrived = joinWritten(now.arrived, shared), shares = now.shares + id)
      else now.to(draft.copy(text = joinWritten(draft.text, shared)), edited(now), asked = null, shares = now.shares + id)
    }
    launcher.dirty()
    return true
  }

  /** The shared text the open field does not show yet, which that field shows from now on. */
  fun takeArrived(): String {
    var arrived = ""
    move { now ->
      if (now.arrived.isEmpty()) return ""
      arrived = now.arrived
      now.to(now.draft.copy(text = now.text), attempt = now.attempt, tap = now.tap, arrived = "")
    }
    return arrived
  }

  /** How many more images the draft takes, once those it holds are read. None when they cannot be. */
  suspend fun room(): Int {
    if (!states.value.isOpen) return 0
    val held = images.tray.first { it.stored != StoredRead.Reading }
    return if (held.stored == StoredRead.Done && states.value.isOpen) held.room else 0
  }

  fun take(sources: List<ImageSource>): Deferred<Intake> {
    taking.incrementAndFetch()
    move { now -> if (now.isOpen) now.to(placed(touched(now.draft)), edited(now), asked = null) else null }
    val taken = images.take(sources, { !states.value.gone }) { persist() }
    launcher.scope.launch {
      taken.join()
      taking.decrementAndFetch()
      if (!endIfEmpty(picksToo = false)) persist()
    }
    return taken
  }

  fun detach(image: String) = images.detach(image) { states.value.isOpen }

  fun retryImages() = images.retry()

  fun saveAgain() {
    launcher.scope.launch { persist() }
  }

  /** The images [tap] waited for are read, or could not be: starts only what it showed, and otherwise says why not. */
  private fun answer(tap: Tap, held: HeldImages) {
    val drawn = tap.seen.images.mapTo(HashSet()) { it.id }
    val failure =
      when {
        held.stored == StoredRead.Failed -> LaunchFailure.ImagesUnread
        held.images.any { it.id !in drawn } || held.preparing > 0 -> LaunchFailure.ImagesFound
        else -> return start(tap.screen, tap.seen, tap.text, tap)
      }
    val now = states.value
    if (now.tap === tap) states.compareAndSet(now, now.to(phase = LaunchPhase.Failed(failure, null)))
  }

  /**
   * Launches [text] and the images [seen], the model the screen drew, shows, only to what it shows. The text is kept as the draft
   * either way, and an image that arrived after the draw is left for a draft of its own. When the destination moved after the
   * screen drew it, nothing is sent and the draft says so; while a choice is blocked nothing is sent. When only the draft's
   * images still being read hold it, the tap waits for them. [waited] is a tap that did.
   */
  fun start(screen: Any, seen: NewThreadModel, text: String, waited: Tap? = null) {
    while (true) {
      val now = states.value
      if (now.phase.holdsDraft || now.thrown || now.gone || now.draft.unread != null || (waited != null && now.tap !== waited)) return
      val locked = now.draft.sent
      val draft = if (locked != null) now.draft else NewThreadPresenter.edited(now.draft, seen, text).let { if (it == now.draft) now.draft else touched(it) }
      val held = images.tray.value
      val drawn = seen.images.mapTo(HashSet()) { it.id }
      val shown = held.images.filter { it.id in drawn }
      val lostSinceTap = waited != null && shown.map { it.id } != seen.images.map { it.id }
      val resolved = resolve(draft)
      val host = resolved.host?.id
      val startable = host != null && NewThreadPresenter.canStart(draft, resolved, held.copy(images = shown, stored = StoredRead.Done), factsOf(host), now.phase)
      val changed = LaunchPhase.Failed(LaunchFailure.Changed, null)
      val next =
        when {
          lostSinceTap || (locked == null && now.arrived.isNotEmpty()) -> now.to(draft, changed, asked = null)
          !startable -> now.to(draft, if (waited == null) now.phase else changed, asked = null)
          locked == null && !NewThreadPresenter.shows(seen, resolved) -> now.to(draft, changed, asked = null)
          locked == null && held.stored == StoredRead.Reading -> now.to(draft, LaunchPhase.Editing, tap = Tap(screen, seen, text), asked = null)
          else -> now.to(draft, LaunchPhase.Starting, Attempt(host!!, if (locked == null) shown.map { it.id } else emptyList()), asked = Tap(screen, seen, text))
        }
      if (next.draft === now.draft && next.phase == now.phase && next.tap === now.tap) return
      if (!states.compareAndSet(now, next)) continue
      if (next.draft !== now.draft) launcher.dirty()
      val attempt = next.attempt ?: return
      launcher.list()
      launcher.startsAt(attempt.environment, resolved.project)
      scope.launch { launch(attempt, draft, resolved) }
      return
    }
  }

  /** Starts the draft as it is now where the last Start asked for. False when that cannot be done from here and the draft has to be looked at. */
  fun startAgain(): Boolean {
    val now = states.value
    if (now.phase !is LaunchPhase.Failed) return false
    val seen = if (now.draft.sent != null) present(now) else now.asked?.seen ?: return false
    start(this, seen, now.text)
    return states.value.phase == LaunchPhase.Starting
  }

  fun editAgain() {
    move { now ->
      if (now.phase.holdsDraft || now.draft.sent == null || now.thrown || now.gone) return
      now.to(launcher.fresh(now.draft).copy(sent = null), LaunchPhase.Editing)
    }
    launcher.dirty()
    images.reopened()
  }

  /** Hides the draft now and removes it for good after a while. False while a launch of it is out. */
  fun throwAway(): Boolean {
    move { now -> if (now.gone || now.phase.holdsDraft || !holdsWork(now)) return false else now.to(thrown = true) }
    launcher.list()
    removing?.cancel()
    removing = launcher.scope.launch {
      if (!persist()) {
        move { now -> if (now.thrown && !now.gone) now.to(phase = LaunchPhase.Failed(LaunchFailure.NotCleared, null), thrown = false) else null }
        return@launch
      }
      delay(TAKE_BACK_MS)
      remove()
    }
    return true
  }

  fun bringBack() {
    move { now -> if (now.thrown && !now.gone) now.to(thrown = false) else null } ?: return
    removing?.cancel()
    launcher.list()
    launcher.dirty()
  }

  /** Removes a thrown draft from this device. One the store cannot remove stays thrown and goes at the next start. */
  suspend fun remove() {
    move { now -> if (now.thrown && now.screen == null) now.to(gone = true) else return }
    persist()
    over()
  }

  /** The draft without its host, computed for the commit that forgets the host. Changes nothing. */
  class Leaving(val draft: LaunchDraft, val before: State, val after: State) {
    val stored = draft.launcher.storedAs(draft.id, after)
  }

  fun leaving(environment: EnvironmentId): Leaving? {
    val now = states.value
    return without(now, environment)?.let { Leaving(this, now, it) }
  }

  /**
   * A forgotten host takes its project, model, workspace and branch, any launch locked to it and any attempt starting on it. Text,
   * images, access and Plan first stay as an editable draft that waits for the user to pick another host. [leaving] is what was
   * stored with the removal.
   */
  fun hostGone(environment: EnvironmentId, leaving: Leaving?) {
    cachedIndex.value = IndexSlot()
    if (catalog?.demand?.environment == environment) catalog = null
    val now = states.value
    if (now.phase is LaunchPhase.Started && now.draft.environment == environment) {
      launcher.scope.launch { settled() }
      return
    }
    move { state -> if (leaving != null && state === leaving.before) leaving.after else without(state, environment) ?: return }
    launcher.dirty()
  }

  private fun without(now: State, environment: EnvironmentId): State? {
    val draft = now.draft
    if (now.gone || draft.unread != null || now.phase is LaunchPhase.Started || (draft.environment != environment && now.attempt?.environment != environment)) return null
    val next = draft.copy(environment = null, project = null, model = null, lastModel = null, workspace = null, base = null, sent = null, needsHost = holdsWork(now))
    return now.to(if (now.attempt != null || draft.sent != null || draft.tried) launcher.fresh(next) else next, LaunchPhase.Editing)
  }

  /** Makes what the store holds the draft as it is now. False when the store failed and changed nothing; then the draft says so. */
  suspend fun persist(): Boolean =
    withContext(NonCancellable) {
      saving.withLock {
        val now = states.value
        val before = saved
        val started = now.phase is LaunchPhase.Started
        val keeps = isKept(now)
        if (handedOver || (if (before == null) !keeps && !started else keeps && now.savesAs(before))) return@withLock true
        try {
          when {
            started -> handOver(now.draft)
            !keeps -> images.dropping { launcher.store.drop(id) }
            now.draft.unread != null -> launcher.store.markThrown(id, now.thrown)
            else -> launcher.store.save(launcher.storedAs(id, now), now.shares)
          }
          saved = now.takeIf { keeps }
          saveFailed.value = false
          true
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          launcher.onError(failure)
          saveFailed.value = true
          false
        }
      }
    }

  /** The host has the thread: its images go to its first message, and those the launch did not take become a draft of their own. */
  private suspend fun handOver(draft: Draft) {
    val rest = launcher.restOf(draft)
    val left = images.moving { launcher.store.launched(id, claimOf(draft), launcher.storedAs(rest.first, rest.second)) }
    handedOver = true
    if (left > 0) launcher.adopt(rest.first, rest.second, left)
  }

  private fun claimOf(draft: Draft): LaunchClaim? {
    val target = draft.environment ?: return null
    val first = draft.sent?.initialMessage ?: return null
    val messageId = first.messageId ?: return null
    val uploads = CommandWire.attachmentList(first.attachments).map { it.id }
    return if (uploads.isEmpty()) null else LaunchClaim(id, target, messageId.value, uploads)
  }

  private suspend fun launch(attempt: Attempt, draft: Draft, resolved: Resolved) {
    val sentBefore = draft.sent != null
    val lane = launcher.port(attempt.environment) ?: return finish(attempt, if (sentBefore) Outcome.Unconfirmed else Outcome.Offline, sentBefore)
    val session = withTimeoutOrNull(10_000) {
      val live = lane.nextSession(null) {}
      val shell = launcher.shellOf(attempt.environment)
      if (shell != null && live.info.isCompleted && !live.info.isCancelled) {
        val identity = live.info.getCompleted().identity
        combine(shell, launcher.facts, lane.sessions, states) { view, known, connected, state ->
          val host = known[attempt.environment]
          state.attempt !== attempt || connected !== live ||
            (view.confirmedSession === identity && (sentBefore || host?.confirmedSession === identity && host.live))
        }.first { it }
      }
      live.takeIf { lane.sessions.value === it && states.value.attempt === attempt }
    }
    if (session == null) return finish(attempt, if (sentBefore) Outcome.Unconfirmed else Outcome.Offline, sentBefore)
    val launch = draft.sent ?: lock(attempt, lane, session, draft, resolved) ?: return
    if (states.value.attempt !== attempt) return
    val payload = draft.originalPayload ?: LaunchReply.rpc.encode(launch)
    val rpc = Rpc<String, LaunchReply>(LaunchReply.rpc.tag, { text, out -> out.append(text) }, LaunchReply::read)
    val checkpoint = launcher.shellOf(attempt.environment)?.value
    val facts = factsOf(attempt.environment)
    val files = launcher.files.of(attempt.environment)
    val branches = launcher.branches.of(attempt.environment)
    if (!matches(attempt, session, draft, resolved, launch)) {
      if (sentBefore) finish(attempt, Outcome.Unconfirmed, true)
      else changed(attempt, draft)
      return
    }
    fun current(): Boolean {
      if (states.value.attempt !== attempt) return false
      val latest = launcher.shellOf(attempt.environment)?.value
      if (sentBefore) return latest.allowsRetry(session, launch.projectId)
      return checkpoint?.confirmedSession === latest?.confirmedSession && checkpoint?.state?.projects === latest?.state?.projects &&
        facts === factsOf(attempt.environment) && files === launcher.files.of(attempt.environment) && branches === launcher.branches.of(attempt.environment)
    }
    val answer = lane.callOn(session, rpc, payload, ::current)
    val outcome = when {
      answer == Outcome.NotPermitted || answer == Outcome.Offline -> {
        if (sentBefore) Outcome.Unconfirmed
        else if (!current() || lane.sessions.value !== session) {
          changed(attempt, draft)
          return
        } else answer
      }
      else -> answer
    }
    when (outcome) {
      is Outcome.Ok -> {
        val reply = outcome.value
        if (states.value.attempt !== attempt) return
        reply.first?.let { launcher.paintFirst(attempt.environment, reply.threadId, it) }
        reply.unreadable?.let(launcher.onError)
        started(attempt, reply.threadId)
      }
      else -> finish(attempt, outcome, sentBefore)
    }
  }

  private suspend fun changed(attempt: Attempt, draft: Draft) {
    end(attempt) { it.to(draft, LaunchPhase.Failed(LaunchFailure.Changed, null)) } ?: return
    persist()
  }

  private fun ShellView?.allowsRetry(session: SessionPort, project: ProjectId): Boolean {
    if (this == null || !session.info.isCompleted || session.info.isCancelled) return false
    return confirmedSession === session.info.getCompleted().identity && state?.projects?.get(project.value)?.archivedAt?.isPresent == false
  }

  private fun matches(attempt: Attempt, session: SessionPort, draft: Draft, drawn: Resolved, launch: LaunchThread): Boolean {
    val shell = launcher.shellOf(attempt.environment)?.value
    val identity = if (session.info.isCompleted && !session.info.isCancelled) session.info.getCompleted().identity else null
    if (shell?.state?.projects?.get(launch.projectId.value)?.archivedAt?.isPresent == true) return false
    if (draft.sent != null) return shell.allowsRetry(session, launch.projectId)
    if (shell?.confirmedSession !== identity) return false
    val facts = factsOf(attempt.environment) ?: return false
    if (!facts.live || facts.confirmedSession !== identity) return false
    val current = resolve(draft)
    if (current.host?.id != attempt.environment || current.folder != drawn.folder || current.workspaceDefault != WorkspaceDefault.Settled || current.base.blocker != null || current.unsupported.isNotEmpty()) return false
    val project = current.project
    if (project != drawn.project && !(drawn.project == ProjectPick.Scratch && project == ProjectPick.Existing(launch.projectId))) return false
    val oldPath = drawn.choices.firstOrNull { it.pick == drawn.project }?.path
    val newPath = current.choices.firstOrNull { it.pick == project }?.path
    if (drawn.project != ProjectPick.Scratch && oldPath != newPath) return false
    if (drawn.project == ProjectPick.Scratch && current.choices.none { it.pick == project && it.isScratch }) return false
    return current.model == drawn.model && current.runtime == drawn.runtime && current.plan == drawn.plan &&
      current.workspace == drawn.workspace && current.base.name == drawn.base.name && current.base.fromRemote == drawn.base.fromRemote && current.base.asksRemote == drawn.base.asksRemote
  }

  private suspend fun started(attempt: Attempt, thread: ThreadId) {
    end(attempt) { now -> now.to(phase = LaunchPhase.Started(ThreadRef(attempt.environment, thread))) } ?: return
    persist()
  }

  private suspend fun permitted(attempt: Attempt, lane: HostPort, session: SessionPort, resolved: Resolved): Boolean {
    val instance = resolved.model?.instanceId
    val folder = resolved.folder
    if (instance == null || folder.isNullOrBlank() || states.value.attempt !== attempt || lane.sessions.value !== session) {
      stop(attempt, LaunchPhase.Failed(LaunchFailure.Changed, null))
      return false
    }
    val reply = lane.callOn(session, PlainRpcs.modeLimits, ModeLimitsQuery(instance, folder)) { states.value.attempt === attempt }
    val reason = when (reply) {
      is Outcome.Ok -> reply.value.limits.firstOrNull { runtimeMode(it.mode) == resolved.runtime }?.reason ?: return true
      is Outcome.Refused -> if (reply.tag == "Unsupported") return true else null
      else -> null
    }
    stop(attempt, LaunchPhase.Failed(LaunchFailure.Changed, reason.orEmpty()))
    return false
  }

  /** Builds the launch, locks the draft on it and stores exactly that. Null when nothing may be sent. */
  private suspend fun lock(attempt: Attempt, lane: HostPort, session: SessionPort, draft: Draft, resolved: Resolved): LaunchThread? {
    val projectId =
      when (val project = resolved.project) {
        is ProjectPick.Existing -> project.id
        ProjectPick.Scratch ->
          when (val made = lane.callOn(session, PlainRpcs.ensureScratch, Unit)) {
            is Outcome.Ok -> made.value.projectId
            else -> return null.also { finish(attempt, made, sentBefore = false) }
          }
        null -> return null.also { stop(attempt, LaunchPhase.Editing) }
      }
    if (attempt.images.isNotEmpty() && !permitted(attempt, lane, session, resolved)) return null
    val attachments =
      when (val uploaded = uploaded(attempt)) {
        is UploadOutcome.Uploaded -> uploaded.refs.values.toList()
        UploadOutcome.Later -> return null.also { stop(attempt, LaunchPhase.Failed(LaunchFailure.ImagesNotUploaded, null)) }
        is UploadOutcome.Refused -> return null.also { stop(attempt, LaunchPhase.Failed(LaunchFailure.ImageRefused, uploaded.reason)) }
      }
    if (states.value.attempt !== attempt) return null
    if (!permitted(attempt, lane, session, resolved)) return null
    val built = NewThreadPresenter.launchOf(draft, resolved, projectId, attachments) ?: return null.also { stop(attempt, LaunchPhase.Editing) }
    if (lane.sessions.value !== session || !matches(attempt, session, draft, resolved, built)) {
      stop(attempt, LaunchPhase.Failed(LaunchFailure.Changed, null))
      return null
    }
    end(attempt) { now -> now.to(draft.copy(environment = attempt.environment, sent = built, originalPayload = null), LaunchPhase.Starting, attempt) } ?: return null
    if (persist()) return built
    end(attempt) { now -> now.to(draft, LaunchPhase.Failed(LaunchFailure.NotSaved, null)) }
    launcher.dirty()
    return null
  }

  private suspend fun uploaded(attempt: Attempt): UploadOutcome =
    try {
      images.upload(attempt.environment, attempt.images)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      launcher.onError(failure)
      UploadOutcome.Later
    }

  /** Ends [attempt], which sent nothing, with [phase]. */
  private suspend fun stop(attempt: Attempt, phase: LaunchPhase) {
    end(attempt) { now -> now.to(phase = phase) } ?: return
    persist()
  }

  /**
   * Ends [attempt], which has no thread to show. A launch the host may have accepted stays locked, so only the same one goes
   * again. One it proved it did not accept opens again: the host answers a repeat of its command id with the same no forever, so
   * the next try gets a new one. It keeps the thread id, which the host takes once, so no try can make a second thread.
   */
  private suspend fun finish(attempt: Attempt, outcome: Outcome<*>, sentBefore: Boolean) {
    val phase = failed(outcome)
    val error = (outcome as? Outcome.Refused)?.let { LaunchError.of(it.error) }
    end(attempt) { now ->
      when {
        now.draft.sent == null -> now.to(phase = phase)
        error != null && error.provesNothingStarted(sentBefore, now.draft.tried) ->
          now.to(now.draft.copy(sent = null, originalPayload = null, commandId = launcher.newId(), tried = true), refused(error, now.draft.sent))
        error != null -> now.to(phase = LaunchPhase.Failed(LaunchFailure.Unconfirmed, error.words.orEmpty()))
        !sentBefore && (outcome is Outcome.Offline || outcome is Outcome.NotPermitted) -> now.to(now.draft.copy(sent = null), phase)
        else -> now.to(phase = phase)
      }
    } ?: return
    if (error?.refusesBase == true) launcher.visit()
    persist()
  }

  private fun refused(error: LaunchError, sent: LaunchThread): LaunchPhase =
    if (error.refusesBase) LaunchPhase.Failed(LaunchFailure.BaseRefused, sent.workspaceStrategy.baseRef) else LaunchPhase.Failed(LaunchFailure.Refused, error.words)

  private inline fun end(attempt: Attempt, next: (State) -> State): State? = move { now -> if (now.attempt !== attempt) null else next(now) }

  private fun failed(outcome: Outcome<*>): LaunchPhase =
    when (outcome) {
      is Outcome.Ok -> LaunchPhase.Editing
      is Outcome.Refused -> LaunchPhase.Failed(LaunchFailure.Refused, outcome.message)
      Outcome.Offline -> LaunchPhase.Failed(LaunchFailure.Offline, null)
      Outcome.NotPermitted -> LaunchPhase.Failed(LaunchFailure.NotPermitted, null)
      Outcome.Unconfirmed -> LaunchPhase.Failed(LaunchFailure.Unconfirmed, null)
      is Outcome.Unreadable -> LaunchPhase.Failed(LaunchFailure.Unreadable, null)
    }

  /** The thread this draft made, or may have made, whose place in the host's list settles it. */
  private fun expected(now: State): ThreadRef? {
    val phase = now.phase
    if (phase is LaunchPhase.Started) return phase.ref
    val draft = now.draft
    val mayExist = draft.sent != null || draft.unread != null || draft.tried
    return draft.environment?.takeIf { mayExist && now.attempt == null && !now.thrown && !now.gone }?.let { ThreadRef(it, draft.threadId) }
  }

  private suspend fun settleOnceListed(thread: ThreadRef) {
    val environment = thread.environmentId
    val listed: suspend () -> Unit = {
      launcher.hosts.map { all -> all.firstOrNull { it.id == environment }?.link }.distinctUntilChanged()
        .flatMapLatest { launcher.shellOf(environment) ?: emptyFlow() }
        .first { it.state?.threads?.get(thread.threadId.value) != null }
    }
    if (states.value.phase is LaunchPhase.Started) withTimeoutOrNull(LISTED_WITHIN_MS) { listed() } else listed()
    move { now -> if (expected(now) != thread) return else now.to(phase = LaunchPhase.Started(thread)) }
    launcher.scope.launch { settled() }
  }

  /** The thread is on its host's own list, or that host is gone: the draft has nothing left to say. */
  private suspend fun settled() {
    while (!persist()) delay(SETTLE_AGAIN_MS)
    move { now -> if (now.gone) null else now.to(gone = true) } ?: return
    over()
  }

  private companion object {
    /** Longer than any Undo is offered. */
    const val TAKE_BACK_MS = 15_000L
    const val LISTED_WITHIN_MS = 60_000L
    const val SETTLE_AGAIN_MS = 30_000L
  }
}

/** One draft as a list shows it, before its project and host have names. */
internal data class Listing(
  val draft: String,
  val line: String,
  val images: Int,
  val environment: EnvironmentId?,
  val project: ProjectPick?,
  val phase: LaunchPhase,
  val locked: Boolean,
  val unreadable: String?,
  val unsaved: Boolean,
  val touchedAtMs: Long,
)
