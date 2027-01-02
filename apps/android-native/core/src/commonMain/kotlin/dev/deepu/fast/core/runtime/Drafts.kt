package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.DraftRemainder
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.present.Refusal
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class ParkedSubmit(
  val messageId: String,
  val mode: SendMode,
  val attachments: List<AttachmentRef>,
  val submit: (OperationId, ThreadIntent) -> Deferred<IntentResult>,
  val unsent: (OperationId, Refusal) -> Unit,
  val pausedSeen: Set<RunId> = emptySet(),
)

@OptIn(ExperimentalAtomicApi::class)
internal class Drafts(
  private val user: UserStore,
  private val scope: CoroutineScope,
  private val saveDelayMs: Long,
  private val grantOf: (EnvironmentId) -> GrantLease?,
  private val onError: (Throwable) -> Unit,
  private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
) {
  private val directories = AtomicReference<Map<EnvironmentId, Map<ThreadId, DraftSlot>>>(emptyMap())

  fun open(env: EnvironmentId) {
    while (true) {
      val current = directories.load()
      if (env in current || directories.compareAndSet(current, current + (env to emptyMap()))) return
    }
  }

  fun bind(ref: ThreadRef, observing: Boolean = false): DraftSlot.Bind? {
    while (true) {
      val current = directories.load()
      val directory = current[ref.environmentId] ?: return null
      val held = directory[ref.threadId]
      if (held != null) {
        held.tryBind(observing)?.let { return it }
        directories.compareAndSet(current, current + (ref.environmentId to directory - ref.threadId))
        continue
      }
      val slot = DraftSlot(ref, this)
      if (directories.compareAndSet(current, current + (ref.environmentId to directory + (ref.threadId to slot)))) slot.tryBind(observing)?.let { return it }
    }
  }

  /** The grant a save of [slot] goes through: the host's current one, only while its directory still holds that slot. */
  fun grantFor(slot: DraftSlot): GrantLease? {
    val held = directories.load()[slot.ref.environmentId]?.get(slot.ref.threadId)
    return if (held === slot) grantOf(slot.ref.environmentId) else null
  }

  /** A host was installed again: unsaved text writes through its new grant, and a failed read is tried again. */
  fun hostChanged(env: EnvironmentId) {
    directories.load()[env]?.values?.forEach { it.hostChanged() }
  }

  /** Writes every unsaved draft of [env] as soon as its slot is free, and returns once each slot is idle. */
  suspend fun flush(env: EnvironmentId, requireSaved: Boolean = false) {
    val slots = directories.load()[env]?.values.orEmpty()
    for (slot in slots) slot.flush()
    for (slot in slots) slot.awaitIdle()
    if (requireSaved) check(slots.none { it.hasUnsavedDraft }) { "Could not save drafts" }
  }

  fun flushAll() {
    for (directory in directories.load().values) for (slot in directory.values) slot.flush()
  }

  /** Closes the directory of [env] in one step and returns the slots it held. */
  fun close(env: EnvironmentId): Collection<DraftSlot> {
    while (true) {
      val current = directories.load()
      val directory = current[env] ?: return emptyList()
      if (directories.compareAndSet(current, current - env)) return directory.values
    }
  }

  fun closeAll(): Collection<DraftSlot> = directories.exchange(emptyMap()).values.flatMap { it.values }

  internal fun removeIdle(slot: DraftSlot) {
    while (true) {
      val current = directories.load()
      val directory = current[slot.ref.environmentId] ?: return
      if (directory[slot.ref.threadId] !== slot) return
      if (!slot.tryRetire()) return
      if (directories.compareAndSet(current, current + (slot.ref.environmentId to directory - slot.ref.threadId))) return
    }
  }

  internal suspend fun read(ref: ThreadRef) = user.draft(ref.environmentId, ref.threadId)

  internal suspend fun save(grant: GrantLease, ref: ThreadRef, revision: Long, text: String) = user.saveDraft(grant, ref.threadId, revision, text)

  internal fun launch(start: CoroutineStart = CoroutineStart.DEFAULT, block: suspend CoroutineScope.() -> Unit): Job = scope.launch(start = start, block = block)

  internal val delayMs: Long
    get() = saveDelayMs

  internal val maxDelayMs: Long
    get() = maxWaitMs

  internal fun report(failure: Throwable) = onError(failure)

  private companion object {
    const val DEFAULT_MAX_WAIT_MS = 10_000L
  }
}

@OptIn(ExperimentalAtomicApi::class)
internal class DraftSlot(val ref: ThreadRef, private val drafts: Drafts) {
  class Bind(val slot: DraftSlot, val id: Long)

  private class Send(val operation: OperationId, val revision: Long, val parked: ParkedSubmit?)

  private class Piece(val text: String, val send: Send? = null)

  private sealed interface Load {
    data object Pending : Load

    data object Failed : Load

    class Read(val base: Long) : Load

    fun wanted(): Load = if (this == Failed) Pending else this
  }

  private enum class Due { None, Timed, Now }

  private data class State(
    val load: Load = Load.Pending,
    val local: Long = 0,
    val text: String = "",
    val pieces: List<Piece> = emptyList(),
    val answerDrafts: Map<OperationId, String> = emptyMap(),
    val edited: Long = 0,
    val saved: Long = 0,
    val busy: Boolean = false,
    val handles: Int = 0,
    val due: Due = Due.None,
    val refused: Boolean = false,
    val ended: Boolean = false,
    val owner: Long = 0,
  ) {
    val dirty: Boolean
      get() = edited > saved

    fun editedAt(revision: Long): State = copy(edited = revision, refused = false)

    fun refusedAt(attempted: Long): State = if (edited != attempted) this else copy(refused = true, due = if (due == Due.Timed) Due.None else due)

    fun withoutGrant(attempted: Long): State = refusedAt(attempted).copy(due = Due.None)

    val durable: String
      get() = join(answerDrafts.values + pieces.map { it.text } + text)

    val claimable: List<Piece>
      get() = pieces.subList(pieces.indexOfLast { it.send != null } + 1, pieces.size)
  }

  private sealed interface Work {
    data object Load : Work

    class Release(val piece: Piece) : Work

    data object Save : Work
  }

  private val state = AtomicReference(State())
  private val wakes = MutableStateFlow(0)
  private val running = AtomicBoolean(false)
  private val idle = MutableStateFlow(true)
  private val lane = AtomicReference<Job?>(null)
  private val timer = AtomicReference<Job?>(null)
  private val maxTimer = AtomicReference<Job?>(null)

  val unclaimed: StateFlow<Int> = wakes.asStateFlow()

  val ended: Boolean
    get() = state.load().ended

  private val answers = MutableStateFlow<Map<OperationId, String>>(emptyMap())
  val returnedAnswers = answers.asStateFlow()
  private val pendingAnswers = AtomicInt(0)

  val hasUnsavedDraft get() = state.load().dirty

  val hasReservedTurn get() = state.load().pieces.any { it.send != null }

  fun owns(bind: Long) = state.load().owner == bind && !ended

  fun trackAnswer(bind: Long, id: OperationId, text: String, refused: suspend () -> Boolean): Boolean {
    change {
      if (it.owner != bind) return@change null
      it.copy(local = it.local + 1, text = "", answerDrafts = it.answerDrafts + (id to text), due = Due.Now).stamped(it, it.local + 1)
    } ?: return false
    pendingAnswers.addAndFetch(1)
    drafts.launch {
      try {
        if (refused()) answers.update { it + (id to text) } else dismissAnswer(id)
      } finally {
        pendingAnswers.addAndFetch(-1)
        drafts.removeIdle(this@DraftSlot)
      }
    }
    return true
  }

  fun dismissAnswer(id: OperationId) {
    change {
      if (id !in it.answerDrafts) return@change null
      it.copy(local = it.local + 1, answerDrafts = it.answerDrafts - id, due = Due.Now).stamped(it, it.local + 1)
    }
    answers.update { it - id }
    drafts.removeIdle(this)
  }

  fun tryBind(observing: Boolean = false): Bind? {
    val bound = change {
      val next = it.copy(local = it.local + 1, handles = it.handles + 1, load = it.load.wanted())
      if (observing) next else next.forEditor(next.local)
    } ?: return null
    return Bind(this, bound.local)
  }

  private fun State.forEditor(id: Long) = copy(
    owner = id,
    text = "",
    pieces = if (text.isBlank()) pieces else pieces + Piece(text),
  )

  fun activate(id: Long): Long {
    change { if (it.owner >= id) null else it.forEditor(id) }
    return id
  }

  fun unbind() {
    val next = change { it.copy(handles = it.handles - 1, due = if (it.handles == 1) Due.Now else it.due) } ?: return
    if (next.handles == 0) drafts.removeIdle(this)
  }

  fun edit(bind: Long, text: String) {
    change { if (it.owner != bind || it.text == text) null else it.copy(local = it.local + 1, text = text).editedAt(it.local + 1) }
  }

  fun claim(bind: Long, field: String): String? =
    change {
      val taken = it.claimable
      if (it.owner != bind || taken.isEmpty()) return@change null
      val local = it.local + 1
      it.copy(local = local, text = join(taken.map(Piece::text) + field), pieces = it.pieces.dropLast(taken.size)).stamped(it, local)
    }?.text

  fun reserve(bind: Long, operation: OperationId, text: String, parked: ParkedSubmit, keepsText: Boolean = false): Boolean =
    change {
      if (it.owner != bind) return@change null
      val local = it.local + 1
      it.copy(local = local, text = if (keepsText) it.text else "", pieces = it.pieces + Piece(text, Send(operation, local, parked)), load = it.load.wanted()).stamped(it, local)
    } != null

  fun hostChanged() {
    change { it.copy(load = it.load.wanted(), due = if (it.dirty) Due.Now else it.due) }
  }

  fun flush() {
    change { it.copy(due = Due.Now) }
  }

  suspend fun awaitIdle() {
    idle.first { it }
  }

  suspend fun end() {
    swap { it.copy(ended = true) }
    timer.exchange(null)?.cancelAndJoin()
    maxTimer.exchange(null)?.cancelAndJoin()
    lane.load()?.cancelAndJoin()
  }

  internal fun tryRetire(): Boolean {
    val current = state.load()
    val quiet = current.handles == 0 && pendingAnswers.load() == 0 && answers.value.isEmpty() && current.pieces.none { it.send != null } && !current.dirty && !current.busy
    return quiet && state.compareAndSet(current, current.copy(ended = true))
  }

  private fun State.stamped(before: State, local: Long): State = if (durable != before.durable) editedAt(local) else this

  private inline fun swap(transform: (State) -> State?): Pair<State, State>? {
    while (true) {
      val current = state.load()
      if (current.ended) return null
      val next = transform(current) ?: return null
      if (state.compareAndSet(current, next)) return current to next
    }
  }

  private inline fun change(transform: (State) -> State?): State? = swap(transform)?.let { (current, next) -> changed(current, next) }

  private fun changed(current: State, next: State): State {
    val exposed = next.claimable
    if (exposed.isNotEmpty() && exposed != current.claimable) wakes.update { it + 1 }
    if (!next.dirty || next.refused || next.due != Due.None) {
      timer.exchange(null)?.cancel()
      maxTimer.exchange(null)?.cancel()
    } else if (next.edited != current.edited || timer.load() == null) {
      arm()
    }
    if (work(next) != null) kick()
    return next
  }

  private fun arm() {
    val job = drafts.launch(CoroutineStart.LAZY) {
      delay(drafts.delayMs)
      if (timer.compareAndSet(coroutineContext[Job], null)) {
        maxTimer.exchange(null)?.cancel()
        change { if (it.dirty && !it.refused && it.due == Due.None) it.copy(due = Due.Timed) else null }
      }
    }
    timer.exchange(job)?.cancel()
    job.start()
    if (maxTimer.load() == null && drafts.maxDelayMs > drafts.delayMs) {
      val cap = drafts.launch(CoroutineStart.LAZY) {
        delay(drafts.maxDelayMs)
        if (maxTimer.compareAndSet(coroutineContext[Job], null)) {
          timer.exchange(null)?.cancel()
          change { if (it.dirty && !it.refused && it.due == Due.None) it.copy(due = Due.Timed) else null }
        }
      }
      if (maxTimer.compareAndSet(null, cap)) cap.start() else cap.cancel()
    }
  }

  private fun work(current: State): Work? {
    if (current.ended || current.busy) return null
    if (current.load !is Load.Read) return if (current.load == Load.Pending || (current.dirty && current.due != Due.None)) Work.Load else null
    current.pieces.firstOrNull { it.send?.parked != null }?.let { return Work.Release(it) }
    return if (current.dirty && current.due != Due.None) Work.Save else null
  }

  private fun kick() {
    if (!running.compareAndSet(false, true)) return
    idle.value = false
    lane.store(
      drafts.launch {
        try {
          drain()
        } finally {
          running.store(false)
          if (work(state.load()) != null) kick() else idle.value = true
          if (state.load().handles == 0) drafts.removeIdle(this@DraftSlot)
        }
      }
    )
  }

  private suspend fun drain() {
    while (true) {
      val current = state.load()
      when (val next = work(current)) {
        null -> {
          if (current.due == Due.Timed) swap { if (it.due == Due.Timed && work(it) == null) it.copy(due = Due.None) else null }
          return
        }
        Work.Load -> if (!load(current)) return
        is Work.Release -> release(current, next.piece)
        Work.Save -> if (!save(current)) return
      }
    }
  }

  private suspend fun load(current: State): Boolean {
    if (!state.compareAndSet(current, current.copy(busy = true, due = Due.None))) return true
    val stored =
      try {
        drafts.read(ref)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        drafts.report(failure)
        var returned: List<Send> = emptyList()
        change { slot ->
          returned = slot.pieces.mapNotNull { piece -> piece.send?.takeIf { it.parked != null } }
          slot.refusedAt(current.edited).copy(busy = false, load = Load.Failed, pieces = slot.pieces.map { if (it.send?.parked != null) Piece(it.text) else it })
        }
        for (send in returned) checkNotNull(send.parked).unsent(send.operation, Refusal.Storage)
        return false
      }
    val base = maxOf(stored?.revision ?: 0, stored?.sent?.revision ?: 0)
    val text = stored?.text.orEmpty()
    change {
      val loaded = it.copy(load = Load.Read(base), saved = 0, busy = false, refused = false, due = maxOf(it.due, current.due))
      if (text.isBlank()) loaded else loaded.copy(local = it.local + 1, pieces = listOf(Piece(text)) + it.pieces).let { merged -> if (merged.durable != text) merged.editedAt(merged.local) else merged }
    }
    return true
  }

  private suspend fun release(current: State, piece: Piece) {
    val send = checkNotNull(piece.send)
    val parked = checkNotNull(send.parked)
    val base = (current.load as Load.Read).base
    val local = current.local + 1
    val released = Piece(piece.text, Send(send.operation, send.revision, null))
    val remainder = join(current.answerDrafts.values + current.pieces.filter { it !== piece }.map(Piece::text) + current.text)
    val next = current.copy(local = local, pieces = current.pieces.map { if (it === piece) released else it }, busy = true)
    if (!state.compareAndSet(current, next)) return
    val intent = ThreadIntent.Send(piece.text, parked.attachments, parked.mode, base + send.revision, DraftRemainder(base + local, remainder), parked.messageId, parked.pausedSeen)
    val result =
      try {
        parked.submit(send.operation, intent).await()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        null
      }
    change {
      val rest = it.pieces.filter { other -> other !== released }
      when ((result as? IntentResult.Sent)?.result) {
        is SubmitResult.Submitted -> it.copy(busy = false, pieces = rest, saved = maxOf(it.saved, local))
        is SubmitResult.Duplicate -> it.copy(busy = false, pieces = rest, local = it.local + 1).editedAt(it.local + 1)
        else -> it.copy(busy = false, pieces = it.pieces.map { other -> if (other === released) Piece(other.text) else other }, refused = false)
      }
    }
  }

  private suspend fun save(current: State): Boolean {
    val grant = drafts.grantFor(this)
    if (grant == null) {
      swap { it.withoutGrant(current.edited) }
      return false
    }
    val base = (current.load as Load.Read).base
    val edited = current.edited
    val text = current.durable
    if (!state.compareAndSet(current, current.copy(busy = true, due = Due.None))) return true
    val stored =
      try {
        drafts.save(grant, ref, base + edited, text)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        drafts.report(failure)
        false
      }
    change { if (stored) it.copy(busy = false, saved = maxOf(it.saved, edited), refused = false) else it.refusedAt(edited).copy(busy = false) }
    return stored
  }

  private companion object {
    fun join(pieces: List<String>): String = pieces.filter { it.isNotBlank() }.joinToString("\n\n")
  }
}
