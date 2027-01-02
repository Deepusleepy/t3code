package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LaunchImages
import dev.deepu.fast.core.attach.SharedImage
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.BranchQuery
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.ReadProjectFile
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.persist.LaunchClaim
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.persist.StoredLaunchLast
import dev.deepu.fast.core.persist.StoredShare
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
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

/** What the store does for the new threads of this device. Each call is one commit; one that throws changed nothing. */
internal interface LaunchStore {
  /** Stores [draft], and with it that it took [shares]. */
  suspend fun save(draft: StoredLaunchDraft, shares: Set<String>)

  /** What is known to be stored of the share [id], or null when nothing is. */
  suspend fun shared(id: String): StoredShare?

  suspend fun saveLast(last: StoredLaunchLast)

  suspend fun markThrown(draft: String, thrown: Boolean)

  suspend fun drop(draft: String)

  /** Ends [draft], moves the images [claim] names to its first message and any others to [rest], and says how many those were. */
  suspend fun launched(draft: String, claim: LaunchClaim?, rest: StoredLaunchDraft): Int
}

/** Every new thread this device has not seen on its host yet. Each is one [LaunchDraft]; this finds, makes, lists and saves them. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Launcher(
  val scope: CoroutineScope,
  stored: List<StoredLaunchDraft>,
  last: StoredLaunchLast?,
  registered: Set<EnvironmentId>,
  val store: LaunchStore,
  val port: (EnvironmentId) -> HostPort?,
  val hosts: StateFlow<List<EnvironmentModel>>,
  val facts: StateFlow<Map<EnvironmentId, HostFacts>>,
  val shellOf: (EnvironmentId) -> StateFlow<ShellView>?,
  val newId: () -> String,
  val nowMs: () -> Long,
  private val saveDelayMs: Long,
  val onError: (Throwable) -> Unit,
  private val unsent: MutableStateFlow<List<UnsentThread>>,
  val imagesOf: (draft: String) -> LaunchImages = { LaunchImages.None },
  private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
  private val seedLaunch: (EnvironmentId, ThreadId, ThreadState) -> Unit = { _, _, _ -> },
) {
  /** Where the next new thread starts: the place and model the user last picked or launched with. */
  private data class Last(val environment: EnvironmentId?, val project: ProjectPick?, val model: ModelPick?)

  private val lasts = MutableStateFlow(last.restored(registered))
  private var savedLast = lasts.value
  private val drafts = MutableStateFlow<List<LaunchDraft>>(emptyList())
  private val changes = Channel<Unit>(Channel.CONFLATED)

  /** Shares whose draft was started or thrown away in this run. What was still missing of them is not wanted any more. */
  private val over = MutableStateFlow<Set<String>>(emptySet())

  private val visited = MutableStateFlow(0)

  /** Counts what makes a project worth asking about again: a draft opening, the user picking a project whose read failed, and a host turning a branch down. */
  val visits: StateFlow<Int> = visited.asStateFlow()

  /** What each project's t3.json asks for. */
  val files =
    ProjectReads(scope, port, visits, FileAnswer.Reading, FileAnswer.Failed) { session, root ->
      val read = callOn(session, PlainRpcs.readProjectFile, ReadProjectFile(cwd = root, relativePath = PROJECT_FILE, allowMissing = true))
      if (read is Outcome.Ok) workspaceAskedBy(read.value) else FileAnswer.Failed
    }

  /** The branches of each project's repository. */
  val branches =
    ProjectReads<BranchAnswer>(scope, port, visits, BranchAnswer.Reading, BranchAnswer.Failed, lasts = { it != BranchAnswer.NoRepository }) { session, root ->
      val read = callOn(session, PlainRpcs.listBranches, BranchQuery(cwd = root, limit = BRANCHES_SHOWN))
      if (read is Outcome.Ok) read.value.answer() else BranchAnswer.Failed
    }

  init {
    val held = stored.map { row -> restored(row, registered).let { now -> LaunchDraft(row.id, now, row.images, stored = now.draft.environment?.value == row.environment, this, scope) } }
    drafts.value = held
    list()
    if (held.isNotEmpty()) dirty()
    scope.launch {
      for (signal in changes) {
        withTimeoutOrNull(maxWaitMs.coerceAtLeast(saveDelayMs)) {
          while (withTimeoutOrNull(saveDelayMs) { changes.receive() } != null) Unit
        }
        saveAll()
      }
    }
    scope.launch { listed().collect { list() } }
    val thrown = held.filter { it.state.value.thrown }
    if (thrown.isNotEmpty()) scope.launch { for (draft in thrown) draft.remove() }
    if (held.isNotEmpty()) scope.launch { for (draft in held) draft.endIfEmpty(picksToo = nowMs() - draft.state.value.draft.touchedAtMs > PICKS_KEPT_MS) }
  }

  /** Emits when a row of [unsent] may have changed. A host's threads changing is not one of those times. */
  private fun listed(): Flow<Any?> =
    drafts.flatMapLatest { all -> if (all.isEmpty()) flowOf(emptyList()) else combine(all.map { it.listing }) { rows -> rows.filterNotNull() } }
      .distinctUntilChanged()
      .flatMapLatest { rows ->
        val places = rows.mapNotNull { it.environment }.distinct()
        if (places.isEmpty()) hosts
        else hosts.map { all -> all.map { it.id to it.label } }.distinctUntilChanged().flatMapLatest {
          combine(places.map { place -> (shellOf(place) ?: flowOf(null)).map { it?.state?.projects }.distinctUntilChanged { a, b -> a === b } }) { }
        }
      }

  /** Makes [unsent] what the drafts are now. */
  fun list() {
    unsent.update {
      val all = hosts.value
      drafts.value.mapNotNull { it.listedNow }.sortedByDescending { it.touchedAtMs }.map { row ->
        val projects = row.environment?.let { shellOf(it)?.value?.state?.projects }
        val project = (row.project as? ProjectPick.Existing)?.let { projects?.get(it.id.value) }?.takeIf { !it.archivedAt.isPresent }
        UnsentThread(
          draft = row.draft,
          line = row.line,
          images = row.images,
          environment = row.environment,
          host = all.firstOrNull { it.id == row.environment }?.label,
          project = if (row.project == ProjectPick.Scratch) SCRATCH else project?.title,
          folder = project?.let { folderAmong(it, projects!!) },
          state = when (val phase = row.phase) {
            LaunchPhase.Starting -> UnsentState.Starting
            is LaunchPhase.Started -> UnsentState.Started(phase.ref)
            is LaunchPhase.Failed -> if (row.unreadable != null) UnsentState.Unreadable(row.unreadable) else UnsentState.Failed(phase.reason, phase.message)
            LaunchPhase.Editing -> UnsentState.Draft
          },
          unsaved = row.unsaved,
          touchedAtMs = row.touchedAtMs,
        )
      }
    }
  }

  private fun folderAmong(project: Project, all: RecordMap<Project>): String? {
    val alike = ArrayList<String>()
    all.forEach { if (it.title == project.title && !it.archivedAt.isPresent) alike += it.workspaceRoot }
    return if (alike.size > 1) folderOf(project.workspaceRoot, alike) else null
  }

  fun visit() = visited.update { it + 1 }

  /** Asks about the project [pick] again when an answer about it failed. Good answers stand. */
  fun readAgain(environment: EnvironmentId?, pick: ProjectPick) {
    val project = (pick as? ProjectPick.Existing)?.id ?: return
    if (files.hasFailed(environment, project) || branches.hasFailed(environment, project)) visit()
  }

  fun findBranches(environment: EnvironmentId, project: ProjectId, root: String, query: String, current: () -> Boolean): Deferred<List<Branch>?> {
    val lane = port(environment)
    val session = lane?.sessions?.value
    fun matches(): Boolean {
      val row = shellOf(environment)?.value?.state?.projects?.get(project.value) ?: return false
      return current() && !row.archivedAt.isPresent && row.workspaceRoot == root && port(environment)?.sessions?.value === session
    }
    return scope.async {
      if (lane == null || session == null || !matches()) return@async null
      val found = lane.callOn(session, PlainRpcs.listBranches, BranchQuery(root, query, BRANCHES_SHOWN), ::matches)
      if (found is Outcome.Ok && matches()) found.value.branches() else null
    }
  }

  private fun find(id: String): LaunchDraft? = drafts.value.firstOrNull { it.id == id }

  private fun add(draft: LaunchDraft): LaunchDraft {
    while (true) {
      val now = drafts.value
      now.firstOrNull { it.id == draft.id }?.let { return it }
      if (drafts.compareAndSet(now, now + draft)) return draft
    }
  }

  private fun blank(id: String): LaunchDraft {
    val place = lasts.value
    val remembered = place.project
    val project = if (remembered is ProjectPick.Existing && place.environment?.let(shellOf)?.value?.state?.projects?.get(remembered.id.value)?.archivedAt?.isPresent == true) null else remembered
    val draft = Draft(place.environment, project, null, place.model, null, null, null, null, "", ThreadId(newId()), newId(), MessageId(newId()), null, touchedAtMs = nowMs())
    return LaunchDraft(id, LaunchDraft.State(draft, LaunchPhase.Editing), 0, stored = false, this, scope)
  }

  fun remove(draft: LaunchDraft) {
    val now = draft.state.value
    if (now.thrown || now.phase is LaunchPhase.Started) over.update { it + now.shares }
    drafts.update { it - draft }
  }

  /** Opens the draft [id], taking it from wherever else it is open, or an empty one in the place the last thread was made when there is no such draft. */
  fun open(id: String? = null): NewThreadHandle {
    visit()
    val wanted = id ?: newId()
    while (true) {
      val draft = find(wanted) ?: add(blank(wanted))
      val screen = Any()
      if (!draft.opened(screen)) {
        remove(draft)
        continue
      }
      return LiveNewThread(this, draft, screen)
    }
  }

  /**
   * Puts a share into the draft [into] when that can take all of it, or else into one of its own named [id], and answers once
   * its text is stored. Its images wait for that. What one message has no room for goes into more drafts. The store knows which text and which images of
   * the share it has, so handing it over again, also after a restart, adds exactly what is missing.
   */
  suspend fun share(id: String, text: String, images: List<ImageSource>, into: String?): Shared {
    val held = drafts.value.firstOrNull { id in it.state.value.shares }
    if (held == null && id in over.value) return Shared(id, saved = true, emptyList())
    val stored = known(id)
    if (held?.state?.value?.thrown == true) return Shared(held.id, saved = stored != null && images.indices.all { it in stored.images }, emptyList())
    val home = held ?: stored?.let { find(it.draft) } ?: takenBy(id, if (stored == null) text else "", images.size, into)
    if (!home.persist()) return Shared(home.id, saved = false, emptyList())
    val taken = ArrayList<Deferred<Intake>>()
    var left = images.mapIndexedNotNull { index, source -> if (stored != null && index in stored.images) null else SharedImage(id, index, source) }
    var draft = home
    var more = 0
    while (left.isNotEmpty()) {
      val room = draft.room()
      if (room > 0) taken += draft.take(left.take(room))
      left = left.drop(room)
      if (left.isNotEmpty()) draft = "$id+${++more}".let { find(it) ?: add(blank(it)) }
    }
    return Shared(home.id, saved = true, taken)
  }

  private suspend fun known(id: String): StoredShare? =
    try {
      store.shared(id)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
      null
    }

  private suspend fun takenBy(id: String, text: String, images: Int, into: String?): LaunchDraft {
    into?.let(::find)?.let { open -> if (open.room() >= minOf(images, ImageRules.MAX_PER_MESSAGE) && open.receive(id, text)) return open }
    val own = add(blank(id))
    return if (own.receive(id, text)) own else add(blank(newId())).also { it.receive(id, text) }
  }

  fun startAgain(id: String): Boolean = find(id)?.startAgain() == true

  fun throwAway(id: String): Boolean = find(id)?.throwAway() == true

  fun bringBack(id: String) {
    find(id)?.bringBack()
  }

  /** What the launch of [draft] did not take, as a draft of its own in the same place. */
  fun restOf(draft: Draft): Pair<String, Draft> =
    newId() to fresh(draft).copy(model = null, runtime = null, plan = null, workspace = null, base = null, text = "", sent = null, touchedAtMs = nowMs())

  /** Takes in the draft [id] the store just made with [images] images. */
  fun adopt(id: String, draft: Draft, images: Int) {
    add(LaunchDraft(id, LaunchDraft.State(draft, LaunchPhase.Editing), images, stored = true, this, scope))
  }

  fun fresh(draft: Draft): Draft = draft.copy(threadId = ThreadId(newId()), commandId = newId(), messageId = MessageId(newId()), tried = false, originalPayload = null)

  fun startsAt(environment: EnvironmentId?, project: ProjectPick?) {
    lasts.update { it.copy(environment = environment, project = project) }
    dirty()
  }

  fun runsOn(model: ModelPick) {
    lasts.update { it.copy(model = model) }
    dirty()
  }

  /** Something may differ from the store. It is saved shortly, with whatever else changes until then. */
  fun dirty() {
    changes.trySend(Unit)
  }

  fun flush() {
    scope.launch { saveAll() }
  }

  private suspend fun saveAll() {
    val last = lasts.value
    if (last != savedLast) {
      try {
        store.saveLast(last.stored())
        savedLast = last
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        onError(failure)
      }
    }
    for (draft in drafts.value) draft.persist()
  }

  /** What [hostGone] would make of the drafts on [environment]. Changes nothing. */
  fun leaving(environment: EnvironmentId): List<LaunchDraft.Leaving> = drafts.value.mapNotNull { it.leaving(environment) }

  fun hostGone(environment: EnvironmentId, leaving: List<LaunchDraft.Leaving>) {
    files.forget(environment)
    branches.forget(environment)
    lasts.update { if (it.environment == environment) Last(null, null, null) else it }
    for (draft in drafts.value) draft.hostGone(environment, leaving.firstOrNull { it.draft === draft })
  }

  fun paintFirst(target: EnvironmentId, thread: ThreadId, state: ThreadState) {
    try {
      seedLaunch(target, thread, state)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun StoredLaunchLast?.restored(registered: Set<EnvironmentId>): Last {
    val environment = this?.environment?.let(::EnvironmentId)
    if (this == null || (environment != null && environment !in registered)) return Last(null, null, null)
    return Last(environment, pickOf(scratch, project), modelOf(instanceId, model, options))
  }

  private fun Last.stored() = StoredLaunchLast(environment?.value, (project as? ProjectPick.Existing)?.id?.value, project == ProjectPick.Scratch, model?.instanceId, model?.model, model?.options?.encodeOptions())

  private fun restored(stored: StoredLaunchDraft, registered: Set<EnvironmentId>): LaunchDraft.State {
    var failure: RuntimeException? = null
    val sent =
      stored.sent?.let { text ->
        try {
          LaunchThread.read(JsonReader(text)).also { launch -> verify(launch, stored) }
        } catch (unreadable: RuntimeException) {
          failure = unreadable
          onError(unreadable)
          null
        }
      }
    val unread = stored.sent?.takeIf { failure != null }
    val draft =
      Draft(
        environment = stored.environment?.let(::EnvironmentId),
        project = pickOf(stored.scratch, stored.project),
        model = modelOf(stored.instanceId, stored.model, stored.options),
        lastModel = lasts.value.model,
        runtime = stored.runtime?.let { name -> RuntimeMode.entries.firstOrNull { it.name == name } ?: RuntimeMode.Unknown },
        plan = stored.plan,
        workspace = stored.workspace?.let { name -> WorkspaceMode.entries.firstOrNull { it.name == name } },
        base = stored.base,
        text = stored.text.ifBlank { sent?.initialMessage?.text ?: unread?.let(::writtenIn) ?: stored.text },
        threadId = ThreadId(stored.threadId),
        commandId = stored.commandId,
        messageId = MessageId(stored.messageId),
        sent = sent,
        originalPayload = stored.sent,
        needsHost = stored.needsHost,
        tried = stored.tried,
        unread = unread,
        touchedAtMs = stored.touchedAtMs,
      )
    val phase =
      when {
        unread != null -> LaunchPhase.Failed(LaunchFailure.DraftUnreadable, null)
        sent != null -> LaunchPhase.Failed(LaunchFailure.Unconfirmed, null)
        else -> LaunchPhase.Editing
      }
    val lost = unread == null && draft.environment != null && draft.environment !in registered
    val kept = if (lost) fresh(draft).copy(environment = null, project = null, model = null, lastModel = null, workspace = null, base = null, sent = null, needsHost = true) else draft
    return LaunchDraft.State(kept, if (lost) LaunchPhase.Editing else phase, thrown = stored.thrown)
  }

  /** Throws unless [launch] can be shown and sent again as the launch of [stored]. */
  private fun verify(launch: LaunchThread, stored: StoredLaunchDraft) {
    val first = checkNotNull(launch.initialMessage) { "no first message" }
    check(launch.commandId == stored.commandId && launch.threadId?.value == stored.threadId && first.messageId?.value == stored.messageId) { "another draft's launch" }
    decodeOptions(launch.modelSelection.options)
    CommandWire.attachmentList(first.attachments)
  }

  fun storedAs(id: String, now: LaunchDraft.State): StoredLaunchDraft = storedAs(id, now.draft, now.text, now.thrown)

  fun storedAs(id: String, draft: Draft, text: String = draft.text, thrown: Boolean = false) =
    StoredLaunchDraft(
      id = id,
      environment = draft.environment?.value,
      project = (draft.project as? ProjectPick.Existing)?.id?.value,
      scratch = draft.project == ProjectPick.Scratch,
      instanceId = draft.model?.instanceId,
      model = draft.model?.model,
      options = draft.model?.options?.encodeOptions(),
      runtime = draft.runtime?.name,
      plan = draft.plan,
      workspace = draft.workspace?.name,
      base = draft.base,
      text = text,
      threadId = draft.threadId.value,
      commandId = draft.commandId,
      messageId = draft.messageId.value,
      sent = draft.sent?.let { draft.originalPayload ?: LaunchReply.rpc.encode(it) },
      needsHost = draft.environment == null && draft.needsHost,
      tried = draft.tried,
      thrown = thrown,
      touchedAtMs = draft.touchedAtMs,
    )

  private fun pickOf(scratch: Boolean, project: String?): ProjectPick? = if (scratch) ProjectPick.Scratch else project?.let { ProjectPick.Existing(ProjectId(it)) }

  private fun modelOf(instance: String?, model: String?, options: String?): ModelPick? {
    if (instance == null || model == null) return null
    return try {
      ModelPick(instance, model, decodeOptions(options))
    } catch (failure: dev.deepu.fast.core.wire.WireFault) {
      onError(failure)
      ModelPick(instance, model)
    }
  }

  private object LaunchKeys : KeyTable("LaunchThread") {
    val initialMessage = key("initialMessage")
  }

  private object MessageKeys : KeyTable("LaunchMessage") {
    val text = key("text")
  }

  /** The words in a stored launch this build cannot read, or all of it when even those cannot be found. */
  private fun writtenIn(launch: String): String {
    var text: String? = null
    try {
      val r = JsonReader(launch)
      r.readMembers(LaunchKeys) { key ->
        if (key == LaunchKeys.initialMessage && r.isObject()) r.readMembers(MessageKeys) { inner -> if (inner == MessageKeys.text && r.isString()) text = r.readString() else r.skipValue() }
        else r.skipValue()
      }
    } catch (_: RuntimeException) {
      return text ?: launch
    }
    return text ?: launch
  }

  private companion object {
    const val SCRATCH = "Scratch"

    /** How long picks without a word written wait for the screen they were made on. */
    const val PICKS_KEPT_MS = 24 * 3_600_000L
    const val DEFAULT_MAX_WAIT_MS = 10_000L
  }
}
