package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.engine.ThreadLease
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.DraftRemainder
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.UserStore
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a send needs once its slot releases it to the thread. */
internal class ParkedSubmit(val lease: ThreadLease, val messageId: String, val mode: SendMode, val attachments: List<AttachmentRef>)

/**
 * The drafts of every open host: one slot per thread, in one directory per host. A slot outlives
 * owners and engines, so a re-pair or an eviction never cancels a load or a save in flight. Forget
 * and reset close a host's directory first, so after that instant no slot of the host can be made.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Drafts(
  private val user: UserStore,
  private val scope: CoroutineScope,
  private val saveDelayMs: Long,
  private val grantOf: (EnvironmentId) -> GrantLease?,
  private val onError: (Throwable) -> Unit,
) {
  private val directories = AtomicReference<Map<EnvironmentId, Map<ThreadId, DraftSlot>>>(emptyMap())

  fun open(env: EnvironmentId) {
    while (true) {
      val current = directories.load()
      if (env in current || directories.compareAndSet(current, current + (env to emptyMap()))) return
    }
  }

  /** The slot of [ref] with one more handle on it, or null when the host has no directory. */
  fun bind(ref: ThreadRef): DraftSlot? {
    while (true) {
      val current = directories.load()
      val directory = current[ref.environmentId] ?: return null
      val held = directory[ref.threadId]
      if (held != null) {
        if (held.tryBind()) return held
        directories.compareAndSet(current, current + (ref.environmentId to directory - ref.threadId))
        continue
      }
      val slot = DraftSlot(ref, this)
      if (directories.compareAndSet(current, current + (ref.environmentId to directory + (ref.threadId to slot))) && slot.tryBind()) return slot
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
  suspend fun flush(env: EnvironmentId) {
    val slots = directories.load()[env]?.values.orEmpty()
    for (slot in slots) slot.flush()
    for (slot in slots) slot.awaitIdle()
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

  internal fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

  internal val delayMs: Long
    get() = saveDelayMs

  internal fun report(failure: Throwable) = onError(failure)
}

/**
 * The draft of one thread. Its state is one value changed by compare-and-set, so the main thread's
 * edits and claims never wait. One lane per slot runs its store calls, a load, a save or a submit,
 * one at a time, in that order of need.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class DraftSlot(val ref: ThreadRef, private val drafts: Drafts) {
  class Reservation(val operation: OperationId, val revision: Long, val text: String, val parked: ParkedSubmit?, val remainderLocal: Long = 0)

  private class State(
    val base: Long?,
    val local: Long,
    val text: String,
    val waiting: List<String>,
    val reserved: List<Reservation>,
    val edited: Long,
    val saved: Long,
    val storing: Boolean,
    val returns: Int,
    val handles: Int,
    val loading: Boolean,
    val loadWanted: Boolean,
    val due: Due,
    val refused: Long,
    val ended: Boolean,
  ) {
    val dirty: Boolean
      get() = edited > saved

    val durable: String
      get() = join(waiting + reserved.map { it.text } + text)

    fun copy(
      base: Long? = this.base,
      local: Long = this.local,
      text: String = this.text,
      waiting: List<String> = this.waiting,
      reserved: List<Reservation> = this.reserved,
      edited: Long = this.edited,
      saved: Long = this.saved,
      storing: Boolean = this.storing,
      returns: Int = this.returns,
      handles: Int = this.handles,
      loading: Boolean = this.loading,
      loadWanted: Boolean = this.loadWanted,
      due: Due = this.due,
      refused: Long = this.refused,
      ended: Boolean = this.ended,
    ) = State(base, local, text, waiting, reserved, edited, saved, storing, returns, handles, loading, loadWanted, due, refused, ended)
  }

  private enum class Due { None, Timed, Now }

  private sealed interface Work {
    data object Load : Work

    class Release(val reservation: Reservation) : Work

    data object Save : Work
  }

  private val state =
    AtomicReference(State(null, 0, "", emptyList(), emptyList(), 0, 0, false, 0, 0, false, true, Due.None, NOT_REFUSED, false))
  private val returnCount = MutableStateFlow(0)
  private val running = AtomicBoolean(false)
  private val idle = MutableStateFlow(true)
  private val lane = AtomicReference<Job?>(null)
  private val timer = AtomicReference<Job?>(null)

  val unclaimed: StateFlow<Int> = returnCount.asStateFlow()

  val ended: Boolean
    get() = state.load().ended

  fun tryBind(): Boolean {
    while (true) {
      val current = state.load()
      if (current.ended) return false
      val takesText = current.base != null && current.text.isNotBlank()
      val next =
        if (takesText) current.copy(handles = current.handles + 1, waiting = current.waiting + current.text, text = "", local = current.local + 1, returns = current.returns + 1, loadWanted = true)
        else current.copy(handles = current.handles + 1, loadWanted = true)
      if (state.compareAndSet(current, next)) {
        changed(next)
        return true
      }
    }
  }

  fun unbind() {
    val next = update { it.copy(handles = it.handles - 1, due = if (it.handles == 1) Due.Now else it.due) } ?: return
    changed(next)
    if (next.handles == 0) drafts.removeIdle(this)
  }

  fun edit(text: String) {
    while (true) {
      val current = state.load()
      if (current.ended || current.text == text) return
      val local = current.local + 1
      val next = current.copy(local = local, text = text, edited = local)
      if (state.compareAndSet(current, next)) return changed(next)
    }
  }

  fun claim(field: String): String? {
    while (true) {
      val current = state.load()
      if (current.ended || current.waiting.isEmpty()) return null
      val text = join(current.waiting + field)
      val local = current.local + 1
      val moved = current.copy(local = local, text = text, waiting = emptyList())
      val next = if (moved.durable != current.durable) moved.copy(edited = local) else moved
      if (state.compareAndSet(current, next)) {
        changed(next)
        return text
      }
    }
  }

  /** Reserves [text] for [operation]. False when the slot has ended. */
  fun reserve(operation: OperationId, text: String, parked: ParkedSubmit): Boolean {
    while (true) {
      val current = state.load()
      if (current.ended) return false
      val local = current.local + 1
      val next = current.copy(local = local, text = "", reserved = current.reserved + Reservation(operation, local, text, parked), loadWanted = true)
      if (state.compareAndSet(current, next)) {
        changed(next)
        return true
      }
    }
  }

  fun hostChanged() {
    update { it.copy(loadWanted = true, due = if (it.dirty) Due.Now else it.due) }?.let(::changed)
  }

  fun flush() {
    update { it.copy(due = Due.Now) }?.let(::changed)
  }

  suspend fun awaitIdle() {
    idle.first { it }
  }

  /** Ends the slot for good: it writes nothing more and turns late answers into nothing. */
  suspend fun end() {
    update { it.copy(ended = true) }
    timer.exchange(null)?.cancelAndJoin()
    lane.load()?.cancelAndJoin()
  }

  internal fun tryRetire(): Boolean {
    val current = state.load()
    val quiet = current.handles == 0 && current.reserved.isEmpty() && !current.dirty && !current.storing && !current.loading
    return quiet && state.compareAndSet(current, current.copy(ended = true))
  }

  private fun update(change: (State) -> State): State? {
    while (true) {
      val current = state.load()
      if (current.ended) return null
      val next = change(current)
      if (state.compareAndSet(current, next)) return next
    }
  }

  private fun changed(next: State) {
    returnCount.update { maxOf(it, next.returns) }
    if (next.dirty && next.edited > next.refused && next.due == Due.None && timer.load() == null) arm()
    if (work(next) != null) kick()
  }

  private fun arm() {
    val job = drafts.launch {
      delay(drafts.delayMs)
      timer.store(null)
      update { if (it.dirty && it.edited > it.refused && it.due == Due.None) it.copy(due = Due.Timed) else it }?.let(::changed)
    }
    if (!timer.compareAndSet(null, job)) job.cancel()
  }

  private fun work(current: State): Work? {
    if (current.ended || current.storing || current.loading) return null
    if (current.base == null) return if (current.loadWanted) Work.Load else null
    current.reserved.firstOrNull { it.parked != null }?.let { return Work.Release(it) }
    if (!current.dirty) return null
    return when (current.due) {
      Due.None -> null
      Due.Now -> Work.Save
      Due.Timed -> if (current.reserved.isNotEmpty() && current.edited <= current.reserved.last().revision) null else Work.Save
    }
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
          if (current.due == Due.Timed && current.dirty) update { if (it.due == Due.Timed) it.copy(due = Due.None) else it }
          return
        }
        Work.Load -> if (!load(current)) return
        is Work.Release -> release(current, next.reservation)
        Work.Save -> if (!save(current)) return
      }
    }
  }

  private suspend fun load(current: State): Boolean {
    if (!state.compareAndSet(current, current.copy(loading = true, loadWanted = false))) return true
    val stored =
      try {
        drafts.read(ref)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        drafts.report(failure)
        update { returned(it.copy(loading = false), it.reserved.filter { reservation -> reservation.parked != null }) }?.let(::changed)
        return false
      }
    val base = maxOf(stored?.revision ?: 0, stored?.sent?.revision ?: 0)
    val text = stored?.text.orEmpty()
    update {
      val loaded = it.copy(base = base, saved = 0, loading = false)
      if (text.isBlank()) return@update loaded
      val holds = it.text.isNotBlank() || it.reserved.isNotEmpty() || it.waiting.isNotEmpty()
      val local = it.local + 1
      val merged = loaded.copy(waiting = listOf(text) + it.waiting, returns = it.returns + 1, local = local)
      if (holds) merged.copy(edited = local) else merged
    }?.let(::changed)
    return true
  }

  private suspend fun release(current: State, reservation: Reservation) {
    val parked = checkNotNull(reservation.parked)
    val base = checkNotNull(current.base)
    val local = current.local + 1
    val remainder = join(current.waiting + current.reserved.filter { it !== reservation }.map { it.text } + current.text)
    val released = Reservation(reservation.operation, reservation.revision, reservation.text, null, local)
    val next = current.copy(local = local, reserved = current.reserved.map { if (it === reservation) released else it }, storing = true)
    if (!state.compareAndSet(current, next)) return
    val intent = ThreadIntent.Send(reservation.text, parked.attachments, parked.mode, base + reservation.revision, DraftRemainder(base + local, remainder), parked.messageId)
    val result =
      try {
        parked.lease.submit(reservation.operation, intent).await()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        null
      }
    update { resolved(it, released, result) }?.let(::changed)
  }

  private fun resolved(current: State, reservation: Reservation, result: IntentResult?): State {
    val rest = current.reserved.filter { it !== reservation }
    val idle = current.copy(reserved = rest, storing = false)
    val sent = (result as? IntentResult.Sent)?.result
    return when (sent) {
      is SubmitResult.Submitted -> idle.copy(saved = maxOf(current.saved, reservation.remainderLocal))
      is SubmitResult.Duplicate -> idle.copy(local = current.local + 1, edited = current.local + 1)
      else -> returned(idle, listOf(reservation))
    }
  }

  private fun returned(current: State, reservations: List<Reservation>): State {
    if (reservations.isEmpty()) return current
    val texts = reservations.map { it.text }.filter { it.isNotBlank() }
    val local = current.local + 1
    return current.copy(
      reserved = current.reserved.filter { it !in reservations },
      waiting = current.waiting + texts,
      returns = current.returns + 1,
      local = local,
      edited = local,
    )
  }

  private suspend fun save(current: State): Boolean {
    val grant = drafts.grantFor(this)
    if (grant == null) {
      update { it.copy(due = Due.None, refused = it.edited) }
      return false
    }
    val base = checkNotNull(current.base)
    val edited = current.edited
    val text = current.durable
    if (!state.compareAndSet(current, current.copy(storing = true, due = Due.None))) return true
    val stored =
      try {
        drafts.save(grant, ref, base + edited, text)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        drafts.report(failure)
        false
      }
    update { if (stored) it.copy(storing = false, saved = maxOf(it.saved, edited)) else it.copy(storing = false, refused = edited) }?.let(::changed)
    return stored
  }

  private companion object {
    const val NOT_REFUSED = -1L

    fun join(pieces: List<String>): String = pieces.filter { it.isNotBlank() }.joinToString("\n\n")
  }
}
