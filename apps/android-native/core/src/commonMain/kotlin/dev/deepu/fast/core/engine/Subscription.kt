package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

internal enum class ValueKind {
  /** A whole new state. It is validated, then swapped in at once. */
  Replacement,

  /** Detail about records already held. It applies at once and is never a base. */
  Enrichment,
  Marker,
  Delta,

  /** The host cannot serve the cursor it was asked from. */
  FreshRequired,
}

internal sealed interface Reduced<out S> {
  class Applied<S>(val state: S) : Reduced<S>

  data object Unchanged : Reduced<Nothing>

  data object FreshRequired : Reduced<Nothing>

  /** [resync] is true when the state can no longer follow the stream and must be asked for again. */
  class Rejected(val detail: String, val form: OptIn?, val resync: Boolean) : Reduced<Nothing>
}

internal fun interface ChunkDecoder<V> {
  /** Appends the values of one chunk to [out]. Throws `WireFault` when the chunk cannot be read. */
  fun decode(text: String, start: Int, end: Int, out: MutableList<V>)
}

/** What makes a stream a thread or a shell: its wire, its reduction, and how it starts and ends. */
internal interface StreamSpec<S : Any, V> {
  val key: StreamKey
  val stream: OptInStream
  val tag: String

  /** The blob layout version a stored state must have. */
  val schema: Int

  /** Whether a state of this stream may be stored and resumed from disk. */
  val storesBase: Boolean

  fun payload(after: Seq, optIns: OptInSet): String

  /** A new decoder for one attempt. Decoders keep state, so attempts never share one. */
  fun decoder(): ChunkDecoder<V>

  fun classify(value: V): ValueKind

  /** The sequence a completion marker vouches for, or [Seq.None]. */
  fun through(marker: V): Seq

  fun reduce(state: S?, value: V): Reduced<S>

  fun cursor(state: S): Seq

  fun withCursor(state: S, cursor: Seq): S

  /** True once nothing more can happen to the resource, as for a deleted thread. */
  fun terminal(state: S): Boolean

  fun markerExpected(info: ServerInfo): Boolean
}

internal class StoredBase<S>(val basis: CacheBasis, val state: S)

/** One id source for every attempt, timer and retry of an engine, so an id never names two things. */
@kotlin.OptIn(ExperimentalAtomicApi::class)
internal class AttemptIds {
  private val last = AtomicLong(0)

  fun next(): Long = last.incrementAndFetch()
}

/** The effects a subscription asks its owner for. None of them suspends or calls back before returning. */
internal interface SubscriptionHost {
  fun subscribe(attempt: Long, payload: String): StreamHandle

  /** Reads the stored base at [seq] and answers with `baseLoaded(attempt, baseGen, ...)`. */
  fun loadBase(attempt: Long, baseGen: Long, seq: Seq)

  /** Replaces any earlier deadline. Answers with `deadline(attempt)`. */
  fun armDeadline(attempt: Long, afterMs: Long)

  fun disarmDeadline()

  /** Answers with `retry(token)`. */
  fun retryLater(token: Long, afterMs: Long)

  fun report(fault: StreamFault)

  fun nowMs(): Long
}

/**
 * The subscription state machine, written once for shell and thread. It decides when to ask, from
 * where, what to hold and when held replay may touch state. It runs inside its owner: every input
 * names the attempt, base generation or session it was produced under and is dropped when that is
 * no longer current.
 */
internal class Subscription<S : Any, V>(
  private val spec: StreamSpec<S, V>,
  private val host: SubscriptionHost,
  private val owner: Owner,
  private val forms: FormLedger,
  private val ids: AttemptIds,
  private val limits: StreamLimits,
) {
  private class Attempt<S, V>(val id: Long, val after: Seq, val requested: OptInSet, var direct: Boolean) {
    lateinit var handle: StreamHandle
    val held = ArrayList<V>()
    var loading = false
    var loaded: StoredBase<S>? = null
    var proven = false
    var marker = false
    var through = Seq.None
    var live = false
    var faulted = false
  }

  var state: S? = null
    private set

  /** Bumps whenever the base is replaced, restored or dropped. Work started under an older one is stale. */
  var baseGen = 0L
    private set

  /** True while [state] is a complete, unfaulted base at its cursor: the only kind that is stored or resumed from. */
  var baseValid = false
    private set

  var freshness: Freshness = Freshness.Stale(StaleReason.Paused)
    private set

  /** How many attempts reached their marker. A reader waiting for a refresh watches this move. */
  var completions = 0L
    private set

  val isLive: Boolean
    get() = attempt?.live == true

  private var representation = OptInSet.None
  private var receivedAtMs = 0L
  private var identityBuild: String? = null
  private var identityMigration: Int? = null
  private var epoch = NO_SESSION
  private var info: ServerInfo? = null
  private var wanted = false
  private var durable = Seq.None
  private var attempt: Attempt<S, V>? = null
  private var retryToken = NO_RETRY
  private var changes = 0
  private var gaveUp = false
  private var rejections = 0
  private var resyncedForRejections = false
  private var decodeFaultAt = Seq.None
  private var decodeFaultPending = false
  private var staleMessages = 0L
  private val ledger = FaultLedger(limits)

  /** Inputs dropped because their attempt, generation or session was no longer current. */
  val dropped: Long
    get() = staleMessages

  fun basis(): CacheBasis? {
    val build = identityBuild ?: return null
    if (state == null) return null
    return CacheBasis(owner, build, identityMigration, representation, spec.schema, receivedAtMs)
  }

  /** The changes since the last call, as [Change] bits. */
  fun takeChanges(): Int = changes.also { changes = 0 }

  /** The cursor of the base on disk, used only while nothing is resident. */
  fun durable(seq: Seq) {
    durable = seq
  }

  fun attach(epoch: Long, info: ServerInfo?) {
    if (this.epoch != epoch) {
      if (this.epoch != NO_SESSION) sessionLost(this.epoch)
      this.epoch = epoch
    }
    if (info != null) this.info = info
    wanted = true
    start()
  }

  fun detach() {
    wanted = false
    retryToken = NO_RETRY
    attempt?.handle?.cancel()
    attempt = null
    host.disarmDeadline()
    settle(StaleReason.Paused)
  }

  fun sessionLost(epoch: Long) {
    if (epoch != this.epoch) {
      staleMessages++
      return
    }
    this.epoch = NO_SESSION
    info = null
    attempt = null
    retryToken = NO_RETRY
    rejections = 0
    resyncedForRejections = false
    gaveUp = false
    host.disarmDeadline()
    val offline = Freshness.Stale(StaleReason.Offline)
    if (freshness == Freshness.Deleted || freshness == Freshness.Forbidden || freshness == offline) return
    freshness = offline
    changes = changes or Change.FRESHNESS
  }

  fun serverInfo(epoch: Long, info: ServerInfo) {
    if (epoch != this.epoch) {
      staleMessages++
      return
    }
    this.info = info
    if (state != null && identityBuild == null) {
      identityBuild = info.build
      identityMigration = info.migration
      changes = changes or Change.BASIS
    }
    val current = attempt ?: return
    if (current.direct) tryComplete(current) else prove(current)
  }

  fun values(attemptId: Long, values: List<V>) {
    val current = current(attemptId) ?: return
    if (!current.live) host.armDeadline(current.id, limits.progressMs)
    for (index in values.indices) {
      accept(current, values[index])
      if (attempt !== current) return
    }
    if (!current.live) tryComplete(current)
  }

  /** Nothing of the chunk was applied, so the cursor still stands before it. */
  fun undecodable(attemptId: Long, detail: String, form: OptIn?) {
    val current = current(attemptId) ?: return
    host.report(StreamFault.Undecodable(detail, form))
    noteForm(form)
    val held = state
    val at = if (held == null) Seq.None else spec.cursor(held)
    val repeated = decodeFaultPending && decodeFaultAt == at
    decodeFaultPending = true
    decodeFaultAt = at
    if (held != null && baseValid && !repeated) retryAfterFault(current) else resync(current)
  }

  fun overflow(attemptId: Long, pendingBytes: Long) {
    val current = current(attemptId) ?: return
    host.report(StreamFault.Overflow(pendingBytes))
    retryAfterFault(current)
  }

  fun ended(attemptId: Long, end: StreamEnd) {
    val current = current(attemptId) ?: return
    when (end) {
      StreamEnd.Lost -> {
        attempt = null
        host.disarmDeadline()
        settle(StaleReason.Offline)
      }
      StreamEnd.Completed -> {
        host.report(StreamFault.PrematureEnd)
        retryAfterFault(current)
      }
      is StreamEnd.Refused -> {
        host.report(StreamFault.Refused(end.kind, end.detail))
        when {
          end.kind == RefusalKind.Forbidden -> {
            attempt = null
            host.disarmDeadline()
            freshness = Freshness.Forbidden
            changes = changes or Change.FRESHNESS
          }
          end.kind == RefusalKind.Projection && ledger.projectionError() >= limits.projectionErrors -> giveUp(current, "the host could not build this ${spec.key}")
          else -> retryAfterFault(current)
        }
      }
    }
  }

  fun baseLoaded(attemptId: Long, gen: Long, base: StoredBase<S>?, failure: BaseMismatch?) {
    val current = current(attemptId) ?: return
    if (!current.loading || gen != baseGen) {
      staleMessages++
      return
    }
    current.loading = false
    val mismatch =
      when {
        base == null -> failure ?: BaseMismatch.Absent
        spec.cursor(base.state) != current.after -> BaseMismatch.Sequence
        else -> base.basis.mismatch(owner, current.requested, spec.schema, host.nowMs())
      }
    if (mismatch != null) {
      askFresh(current, mismatch)
      return
    }
    current.loaded = base
    prove(current)
  }

  fun deadline(attemptId: Long) {
    val current = current(attemptId) ?: return
    if (current.live) return
    host.report(StreamFault.Stalled)
    retryAfterFault(current)
  }

  fun retry(token: Long) {
    if (token != retryToken) {
      staleMessages++
      return
    }
    retryToken = NO_RETRY
    start()
  }

  /**
   * Asks again on the same session from the cursor, so the state is known current once the next
   * marker arrives. False when no session is attached; the next one catches up anyway.
   */
  fun refresh(): Boolean {
    val current = attempt ?: return false
    if (!current.live) return true
    current.handle.cancel()
    attempt = null
    start()
    return attempt != null
  }

  /** A change the owner made itself, as a merged fill. [rebase] says the state no longer covers what it did. The owner tracks what it changed. */
  fun edit(next: S, rebase: Boolean) {
    state = next
    if (rebase) baseGen++
  }

  /** Gives up the base and asks for a fresh window. What is held stays shown until the replacement is adopted. */
  fun rewindow() {
    val current = attempt
    dropBase()
    if (current == null) return
    current.handle.cancel()
    attempt = null
    start()
  }

  /** A new lease on a stream that gave up starts it again. */
  fun renew() {
    if (!gaveUp) return
    gaveUp = false
    start()
  }

  private fun current(attemptId: Long): Attempt<S, V>? {
    val current = attempt
    if (current == null || current.id != attemptId) {
      staleMessages++
      return null
    }
    return current
  }

  private fun start() {
    if (!wanted || epoch == NO_SESSION || attempt != null || gaveUp || freshness == Freshness.Forbidden) return
    val held = state
    if (held != null && spec.terminal(held)) return
    val requested = forms.requested(spec.stream)
    val known = info
    var after = Seq.None
    var loading = false
    if (held != null) {
      val basis = basis()
      if (baseValid && basis != null && basis.mismatch(owner, requested, spec.schema, host.nowMs()) == null && (known == null || basis.mismatch(known) == null)) after = spec.cursor(held)
    } else if (spec.storesBase && durable.isKnown) {
      after = durable
      loading = true
    }
    val next = Attempt<S, V>(ids.next(), after, requested, direct = !after.isKnown)
    next.loading = loading
    next.proven = held != null && after.isKnown && known != null
    attempt = next
    freshness = Freshness.Syncing
    changes = changes or Change.FRESHNESS
    next.handle = host.subscribe(next.id, spec.payload(after, requested))
    host.armDeadline(next.id, limits.progressMs)
    if (loading) host.loadBase(next.id, baseGen, after)
  }

  private fun accept(current: Attempt<S, V>, value: V) {
    when (spec.classify(value)) {
      ValueKind.Delta -> if (current.live || current.direct) apply(current, value) else hold(current, value)
      ValueKind.Marker -> {
        current.marker = true
        current.through = spec.through(value)
        tryComplete(current)
      }
      ValueKind.Replacement -> adopt(current, value)
      ValueKind.Enrichment -> apply(current, value)
      ValueKind.FreshRequired -> freshRequired(current)
    }
  }

  private fun hold(current: Attempt<S, V>, value: V) {
    if (current.held.size >= limits.maxHeld) {
      host.report(StreamFault.Overflow(current.held.size.toLong()))
      resync(current)
      return
    }
    current.held += value
  }

  private fun adopt(current: Attempt<S, V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        state = reduced.state
        baseGen++
        baseValid = false
        representation = current.requested
        receivedAtMs = host.nowMs()
        identityBuild = info?.build
        identityMigration = info?.migration
        current.held.clear()
        current.loaded = null
        current.loading = false
        current.direct = true
        current.faulted = false
        changes = changes or Change.REPLACED or Change.CONTENT
        endIfTerminal(current, reduced.state)
      }
      is Reduced.Rejected -> reject(current, reduced)
      Reduced.Unchanged -> Unit
      Reduced.FreshRequired -> freshRequired(current)
    }
  }

  private fun apply(current: Attempt<S, V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        state = reduced.state
        changes = changes or Change.CONTENT
        endIfTerminal(current, reduced.state)
      }
      Reduced.Unchanged -> Unit
      Reduced.FreshRequired -> freshRequired(current)
      is Reduced.Rejected -> reject(current, reduced)
    }
  }

  /** A stream that already asked fresh has no older cursor to give up, so there the request is a fault of the host. */
  private fun freshRequired(current: Attempt<S, V>) {
    if (current.direct) reject(current, Reduced.Rejected("the host asked a fresh stream to start again", null, resync = false))
    else askFresh(current, BaseMismatch.Sequence)
  }

  private fun endIfTerminal(current: Attempt<S, V>, next: S) {
    if (!spec.terminal(next)) return
    current.handle.cancel()
    attempt = null
    host.disarmDeadline()
    baseValid = false
    freshness = Freshness.Deleted
    changes = changes or Change.TERMINAL or Change.FRESHNESS
  }

  /** Makes a base that is now available and identified either proven or the reason to ask fresh. */
  private fun prove(current: Attempt<S, V>) {
    if (current.direct || current.proven || current.loading) return
    val known = info ?: return
    val loaded = current.loaded
    val basis = if (loaded != null) loaded.basis else basis()
    val mismatch = if (basis == null) BaseMismatch.Absent else basis.mismatch(known)
    if (mismatch != null) {
      askFresh(current, mismatch)
      return
    }
    if (loaded != null) {
      state = loaded.state
      baseGen++
      baseValid = true
      representation = loaded.basis.representation
      receivedAtMs = loaded.basis.receivedAtMs
      identityBuild = loaded.basis.serverBuild
      identityMigration = loaded.basis.migration
      current.loaded = null
      changes = changes or Change.RESTORED
    }
    current.proven = true
    tryComplete(current)
  }

  private fun tryComplete(current: Attempt<S, V>) {
    if (current.live) return
    val known = info
    if (!current.marker && (known == null || spec.markerExpected(known))) return
    if (!current.direct) {
      if (!current.proven) return
      val held = current.held
      for (index in held.indices) {
        apply(current, held[index])
        if (attempt !== current) return
      }
      held.clear()
      val caughtUp = state
      if (caughtUp != null && !current.faulted && current.through > spec.cursor(caughtUp)) state = spec.withCursor(caughtUp, current.through)
    }
    if (state == null) {
      host.report(StreamFault.Rejected("the stream completed without a base", null))
      resync(current)
      return
    }
    current.live = true
    if (!current.faulted) baseValid = true
    decodeFaultPending = false
    completions++
    freshness = Freshness.Current
    changes = changes or Change.FRESHNESS or Change.COMPLETED
    host.disarmDeadline()
    ledger.completed(host.nowMs())
  }

  private fun reject(current: Attempt<S, V>, rejected: Reduced.Rejected) {
    current.faulted = true
    if (baseValid) {
      baseValid = false
      changes = changes or Change.BASIS
    }
    host.report(StreamFault.Rejected(rejected.detail, rejected.form))
    noteForm(rejected.form)
    if (rejected.resync) {
      resync(current)
      return
    }
    if (++rejections <= limits.rejections) return
    rejections = 0
    if (resyncedForRejections) {
      giveUp(current, "the host keeps sending values this app cannot apply")
    } else {
      resyncedForRejections = true
      resync(current)
    }
  }

  private fun noteForm(form: OptIn?) {
    if (form != null && forms.fault(form)) host.report(StreamFault.FormDisabled(form))
  }

  /** The base cannot take what the host sent. Nothing was applied, so asking fresh costs one snapshot and cannot repeat. */
  private fun askFresh(current: Attempt<S, V>, mismatch: BaseMismatch) {
    host.report(StreamFault.BaseRefused(mismatch))
    current.handle.cancel()
    attempt = null
    dropBase()
    start()
  }

  private fun resync(current: Attempt<S, V>) {
    dropBase()
    retryAfterFault(current)
  }

  private fun dropBase() {
    durable = Seq.None
    baseGen++
    if (baseValid) {
      baseValid = false
      changes = changes or Change.BASIS
    }
  }

  private fun retryAfterFault(current: Attempt<S, V>) {
    current.handle.cancel()
    attempt = null
    host.disarmDeadline()
    val delayMs = ledger.nextDelayMs(host.nowMs())
    if (delayMs == FaultLedger.GIVE_UP) {
      giveUp(null, "the stream keeps failing")
      return
    }
    settle(StaleReason.Retrying)
    if (delayMs == 0L) {
      start()
    } else {
      retryToken = ids.next()
      host.retryLater(retryToken, delayMs)
    }
  }

  private fun giveUp(current: Attempt<S, V>?, reason: String) {
    current?.handle?.cancel()
    attempt = null
    retryToken = NO_RETRY
    gaveUp = true
    host.disarmDeadline()
    host.report(StreamFault.GaveUp(reason))
    freshness = Freshness.Failed(reason)
    changes = changes or Change.FRESHNESS
  }

  private fun settle(reason: StaleReason) {
    val current = freshness
    if (current == Freshness.Deleted || current == Freshness.Forbidden || current is Freshness.Failed) return
    val next = Freshness.Stale(reason)
    if (current == next) return
    freshness = next
    changes = changes or Change.FRESHNESS
  }

  companion object {
    const val NO_SESSION = -1L
    private const val NO_RETRY = 0L
  }
}

/** What moved inside a subscription since its owner last looked. */
internal object Change {
  const val CONTENT = 1
  const val REPLACED = 2

  /** The state came from the store. It is shown but needs no write. */
  const val RESTORED = 4
  const val FRESHNESS = 8
  const val TERMINAL = 16
  const val COMPLETED = 32

  /** Whether the state may be stored changed, or its basis became known. */
  const val BASIS = 64
}
