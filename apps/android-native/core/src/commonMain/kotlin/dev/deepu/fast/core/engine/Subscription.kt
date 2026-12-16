package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.jvm.JvmInline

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

  /** A value small and plain enough to be applied on the socket reader that decoded it. */
  fun isFastDelta(value: V): Boolean

  /** The sequence a completion marker vouches for, or [Seq.None]. */
  fun through(marker: V): Seq

  fun reduce(state: S?, value: V): Reduced<S>

  fun cursor(state: S): Seq

  fun withCursor(state: S, cursor: Seq): S

  /** False when [state] is of another resource than this stream, as stored bytes filed under the wrong key are. */
  fun owns(state: S): Boolean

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

  /** Wall time, for what is stored or compared with what the host said. */
  fun nowMs(): Long

  /** The monotonic clock, for every interval. */
  fun elapsedMs(): Long

  /** The base on disk this stream resumed from failed on a live socket and must never be offered again, from memory or disk. */
  fun storedBaseRefused() = Unit
}

@JvmInline
internal value class Changes(private val bits: Int) {
  val isEmpty: Boolean
    get() = bits == 0

  operator fun plus(other: Changes): Changes = Changes(bits or other.bits)

  fun any(other: Changes): Boolean = bits and other.bits != 0

  companion object {
    val None = Changes(0)

    val Content = Changes(1)
    val Replaced = Changes(2)

    /** The state came from the store. It is shown but needs no write. */
    val Restored = Changes(4)
    val Freshness = Changes(8)

    val Terminal = Changes(16)
    val Completed = Changes(32)

    /** Whether the state may be stored changed, or its basis became known. */
    val Basis = Changes(64)

    /** The owner changed what is held, as a merged or dropped page. It needs a write. */
    val Amended = Changes(128)

    /** The owner changed only how the state is shown, as a load mark. */
    val Marked = Changes(256)

    /** What was held may no longer be shown at all. */
    val Cleared = Changes(512)
  }
}

/**
 * The subscription state machine, written once for shell and thread. It decides when to ask, from
 * where, what to hold and when held replay may touch state, and it is the only writer of that
 * state. It runs inside its owner: every input names the attempt, base generation or session it was
 * produced under and is dropped when that is no longer current.
 */
internal class Subscription<S : Any, V>(
  private val spec: StreamSpec<S, V>,
  private val host: SubscriptionHost,
  private val owner: Owner,
  private val forms: FormLedger,
  private val ids: AttemptIds,
  private val limits: StreamLimits,
) {
  private sealed interface ResumeBase<out S> {
    data object Loading : ResumeBase<Nothing>

    class Loaded<S>(val stored: StoredBase<S>) : ResumeBase<S>

    data object Resident : ResumeBase<Nothing>

    data object Proven : ResumeBase<Nothing>
  }

  private sealed interface Phase<out S, out V> {
    data object AwaitingReplacement : Phase<Nothing, Nothing>

    data object Replaced : Phase<Nothing, Nothing>

    class Resuming<S, V>(var base: ResumeBase<S>) : Phase<S, V> {
      val held = ArrayList<V>()
    }

    data object Live : Phase<Nothing, Nothing>
  }

  /** [cold]: it resumes from a base on disk, with nothing resident when it started. */
  private class Attempt<S, V>(val id: Long, val after: Seq, val requested: OptInSet, var phase: Phase<S, V>, val cold: Boolean) {
    lateinit var handle: StreamHandle
    var marked = false
    var through = Seq.None
    var batches = 0
    var faulted = false
  }

  private sealed interface Stop {
    val shown: Freshness

    data object Forbidden : Stop {
      override val shown = Freshness.Forbidden
    }

    data object Deleted : Stop {
      override val shown = Freshness.Deleted
    }

    class GaveUp(override val shown: Freshness.Failed) : Stop
  }

  private sealed interface Identity {
    class Known(val build: String, val migration: Int?) : Identity

    class Awaiting(val epoch: Long) : Identity

    data object Unknown : Identity
  }

  var state: S? = null
    private set

  /** Bumps whenever the base is replaced, restored, dropped or ended. Work started under an older one is stale. */
  var baseGen = 0L
    private set

  /** How many attempts reached the end of their catch-up. A reader waiting for a refresh watches this move. */
  var completions = 0L
    private set

  /** True while [state] is a complete, unfaulted base at its cursor from a known host: the only kind that is stored or resumed from. */
  val isStorable: Boolean
    get() = whole && identity is Identity.Known && stop == null

  /** True while [state] is whole and unfaulted but its host has not said who it is yet: a fresh snapshot whose marker beat the host's answer. */
  val isAwaitingIdentity: Boolean
    get() = whole && identity is Identity.Awaiting && stop == null

  /** True once the resource is gone for this grant, deleted or refused. Nothing stored about it may be shown. */
  val isGone: Boolean
    get() = stop === Stop.Deleted || stop === Stop.Forbidden

  /**
   * The session [state] is current on, or [NO_SESSION] while it is not known to be current. Current
   * means the catch-up of this session ended with proof and nothing the host sent since was refused.
   */
  val isLive: Boolean
    get() = attempt?.phase === Phase.Live

  val currentOn: Long
    get() = if (attempt?.phase === Phase.Live && whole) epoch else NO_SESSION

  val freshness: Freshness
    get() {
      stop?.let { return it.shown }
      val current = attempt
      return when {
        current != null ->
          when {
            current.phase !== Phase.Live -> Freshness.Syncing
            whole -> Freshness.Current
            else -> DIVERGED
          }
        !wanted -> PAUSED
        epoch == NO_SESSION -> OFFLINE
        else -> RETRYING
      }
    }

  private var whole = false
  private var identity: Identity = Identity.Unknown
  private var representation = OptInSet.None
  private var receivedAtMs = 0L
  private var epoch = NO_SESSION
  private var info: ServerInfo? = null
  private var wanted = false
  private var durable = Seq.None
  private var restoredUnconfirmed = false
  private var attempt: Attempt<S, V>? = null
  private var stop: Stop? = null
  private var retryToken = NO_RETRY
  private var changes = Changes.None
  private var taken: Freshness = PAUSED
  private var rejections = 0
  private var resyncedForRejections = false
  private var decodeFaultAt: Seq? = null
  private val ledger = FaultLedger(limits)

  fun basis(): CacheBasis? {
    val known = identity as? Identity.Known ?: return null
    if (state == null) return null
    return CacheBasis(owner, known.build, known.migration, representation, spec.schema, receivedAtMs)
  }

  fun takeChanges(): Changes {
    var moved = changes
    changes = Changes.None
    val now = freshness
    if (now != taken) {
      taken = now
      moved += Changes.Freshness
    }
    return moved
  }

  /** The cursor of the base on disk, used only while nothing is resident. */
  fun durable(seq: Seq) {
    if (state == null) durable = seq
  }

  /** A resource this grant was already refused. It is never asked for. */
  fun forbidden() {
    if (stop == null) forbid()
  }

  fun attach(epoch: Long, info: ServerInfo?) {
    if (this.epoch != epoch) {
      if (this.epoch != NO_SESSION) sessionGone()
      this.epoch = epoch
    }
    if (info != null) certify(info)
    wanted = true
    start()
  }

  fun detach() {
    wanted = false
    retryToken = NO_RETRY
    attempt?.handle?.cancel()
    attempt = null
    host.disarmDeadline()
  }

  fun sessionLost(epoch: Long) {
    if (epoch == this.epoch) sessionGone()
  }

  fun serverInfo(epoch: Long, info: ServerInfo) {
    if (epoch != this.epoch) return
    certify(info)
    val current = attempt ?: return
    if (current.phase is Phase.Resuming && !spec.markerExpected(info)) {
      current.handle.cancel()
      attempt = null
      start()
      return
    }
    prove(current)
    if (attempt === current) tryComplete(current)
  }

  fun values(attemptId: Long, values: List<V>) {
    val current = current(attemptId) ?: return
    current.batches++
    if (current.phase !== Phase.Live) host.armDeadline(current.id, limits.progressMs)
    for (index in values.indices) {
      accept(current, values[index])
      if (attempt !== current) return
    }
    tryComplete(current)
  }

  /** Nothing of the chunk was applied, so the cursor still stands before it. */
  fun undecodable(attemptId: Long, detail: String, form: OptIn?) {
    val current = current(attemptId) ?: return
    host.report(StreamFault.Undecodable(detail, form))
    noteForm(form)
    val held = state
    val at = if (held == null) Seq.None else spec.cursor(held)
    val repeated = decodeFaultAt == at
    decodeFaultAt = at
    if (held != null && whole && !repeated) retryAfterFault(current) else resync(current)
  }

  fun overflow(attemptId: Long, pendingBytes: Long) {
    val current = current(attemptId) ?: return
    host.report(StreamFault.Overflow(pendingBytes))
    retryAfterFault(current)
  }

  fun ended(attemptId: Long, end: StreamEnd) {
    val current = current(attemptId) ?: return
    when (end) {
      StreamEnd.Lost -> sessionGone()
      StreamEnd.Completed -> {
        host.report(StreamFault.PrematureEnd)
        dropStoredBaseOf(current)
        retryAfterFault(current)
      }
      is StreamEnd.Refused -> {
        host.report(StreamFault.Refused(end.kind, end.detail))
        when {
          end.kind == RefusalKind.Forbidden -> forbid()
          end.kind == RefusalKind.Projection && ledger.projectionError() >= limits.projectionErrors -> giveUp(current, "the host could not build this ${spec.key}")
          else -> {
            dropStoredBaseOf(current)
            retryAfterFault(current)
          }
        }
      }
    }
  }

  fun baseLoaded(attemptId: Long, gen: Long, base: StoredBase<S>?, failure: BaseMismatch?) {
    val current = current(attemptId) ?: return
    val phase = current.phase as? Phase.Resuming ?: return
    if (phase.base !== ResumeBase.Loading || gen != baseGen) return
    val mismatch =
      when {
        base == null -> failure ?: BaseMismatch.Absent
        !spec.owns(base.state) -> BaseMismatch.Resource
        spec.cursor(base.state) != current.after -> BaseMismatch.Sequence
        else -> base.basis.mismatch(owner, current.requested, spec.schema, host.nowMs())
      }
    if (mismatch != null || base == null) {
      askFresh(current, mismatch ?: BaseMismatch.Absent)
      return
    }
    phase.base = ResumeBase.Loaded(base)
    prove(current)
    if (attempt === current) tryComplete(current)
  }

  fun deadline(attemptId: Long) {
    val current = current(attemptId) ?: return
    if (current.phase === Phase.Live) return
    host.report(StreamFault.Stalled)
    dropStoredBaseOf(current)
    retryAfterFault(current)
  }

  fun retry(token: Long) {
    if (token != retryToken) return
    retryToken = NO_RETRY
    start()
  }

  /** Asks again on the same session from the cursor, so the state is known current once the catch-up ends. Without a live stream there is nothing to ask again: the next attempt catches up anyway. */
  fun refresh() {
    val current = attempt ?: return
    if (current.phase !== Phase.Live) return
    current.handle.cancel()
    attempt = null
    start()
  }

  /**
   * A change the owner worked out beside the stream, as a merged page, a dropped one or a load mark
   * ([Changes.Amended] or [Changes.Marked]). It applies only to the base it was worked out from, so
   * work that outlived a replacement, a deletion or a refusal changes nothing. False when it was dropped.
   */
  fun amend(gen: Long, next: S, kind: Changes): Boolean {
    if (stop != null || gen != baseGen || state == null) return false
    state = next
    changes += kind
    return true
  }

  /** Asks for the state whole again when what is held missed something the host sent. True when it did. */
  fun recoverIfDiverged(): Boolean {
    if (freshness != DIVERGED) return false
    rewindow()
    return true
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
    if (stop !is Stop.GaveUp) return
    stop = null
    start()
  }

  private fun current(attemptId: Long): Attempt<S, V>? = attempt?.takeIf { it.id == attemptId }

  private fun certify(known: ServerInfo) {
    info = known
    val awaiting = identity as? Identity.Awaiting ?: return
    if (awaiting.epoch != epoch) return
    identity = Identity.Known(known.build, known.migration)
    changes += Changes.Basis
  }

  private fun sessionGone() {
    epoch = NO_SESSION
    info = null
    attempt = null
    retryToken = NO_RETRY
    rejections = 0
    resyncedForRejections = false
    if (stop is Stop.GaveUp) stop = null
    if (identity is Identity.Awaiting) {
      identity = Identity.Unknown
      changes += Changes.Basis
    }
    host.disarmDeadline()
  }

  private fun start() {
    if (!wanted || epoch == NO_SESSION || attempt != null || stop != null) return
    val held = state
    val requested = forms.requested(spec.stream)
    val known = info
    val after = resumeFrom(held, requested, known)
    val next = Attempt<S, V>(ids.next(), after, requested, Phase.AwaitingReplacement, cold = held == null && after.isKnown)
    if (next.after.isKnown) next.phase = Phase.Resuming(if (held == null) ResumeBase.Loading else if (known == null) ResumeBase.Resident else ResumeBase.Proven)
    attempt = next
    next.handle = host.subscribe(next.id, spec.payload(next.after, requested))
    if (attempt !== next) return
    host.armDeadline(next.id, limits.progressMs)
    if (held == null && next.after.isKnown) host.loadBase(next.id, baseGen, next.after)
  }

  private fun resumeFrom(held: S?, requested: OptInSet, known: ServerInfo?): Seq {
    if (known != null && !spec.markerExpected(known)) return Seq.None
    if (held == null) return if (spec.storesBase) durable else Seq.None
    val basis = basis()
    val resumable = whole && basis != null && basis.mismatch(owner, requested, spec.schema, host.nowMs()) == null && (known == null || basis.mismatch(known) == null)
    return if (resumable) spec.cursor(held) else Seq.None
  }

  private fun accept(current: Attempt<S, V>, value: V) {
    when (spec.classify(value)) {
      ValueKind.Delta ->
        when (val phase = current.phase) {
          Phase.Live, Phase.Replaced -> apply(current, value)
          is Phase.Resuming -> hold(current, phase, value)
          Phase.AwaitingReplacement -> reject(current, Reduced.Rejected("an event arrived before the snapshot of a fresh stream", null, resync = false))
        }
      ValueKind.Marker -> {
        current.marked = true
        current.through = spec.through(value)
        tryComplete(current)
      }
      ValueKind.Replacement -> adopt(current, value)
      ValueKind.Enrichment -> {
        val phase = current.phase
        if (current.cold && phase is Phase.Resuming) hold(current, phase, value) else if (state != null) apply(current, value)
      }
      ValueKind.FreshRequired -> freshRequired(current)
    }
  }

  private fun hold(current: Attempt<S, V>, phase: Phase.Resuming<S, V>, value: V) {
    if (phase.held.size >= limits.maxHeld) {
      host.report(StreamFault.Overflow(phase.held.size.toLong()))
      resync(current)
      return
    }
    phase.held += value
  }

  private fun adopt(current: Attempt<S, V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        state = reduced.state
        baseGen++
        representation = current.requested
        receivedAtMs = host.nowMs()
        restoredUnconfirmed = false
        identity = info?.let { Identity.Known(it.build, it.migration) } ?: Identity.Awaiting(epoch)
        decodeFaultAt = null
        current.faulted = false
        if (current.phase === Phase.Live) {
          whole = true
        } else {
          whole = false
          current.phase = Phase.Replaced
        }
        changes += Changes.Replaced + Changes.Content
        endIfTerminal(current, reduced.state)
      }
      is Reduced.Rejected -> {
        if (current.phase !== Phase.Live) current.phase = Phase.AwaitingReplacement
        reject(current, reduced)
      }
      Reduced.Unchanged -> Unit
      Reduced.FreshRequired -> freshRequired(current)
    }
  }

  private fun apply(current: Attempt<S, V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        state = reduced.state
        progressed(reduced.state)
        changes += Changes.Content
        endIfTerminal(current, reduced.state)
      }
      Reduced.Unchanged -> Unit
      Reduced.FreshRequired -> freshRequired(current)
      is Reduced.Rejected -> reject(current, reduced)
    }
  }

  private fun progressed(next: S) {
    val faultAt = decodeFaultAt ?: return
    if (spec.cursor(next) > faultAt) decodeFaultAt = null
  }

  private fun freshRequired(current: Attempt<S, V>) {
    if (current.phase is Phase.Resuming) askFresh(current, BaseMismatch.Sequence)
    else reject(current, Reduced.Rejected("the host asked a fresh stream to start again", null, resync = false))
  }

  private fun endIfTerminal(current: Attempt<S, V>, next: S) {
    if (!spec.terminal(next)) return
    current.handle.cancel()
    attempt = null
    host.disarmDeadline()
    whole = false
    baseGen++
    stop = Stop.Deleted
    changes += Changes.Terminal
  }

  private fun forbid() {
    attempt?.handle?.cancel()
    attempt = null
    retryToken = NO_RETRY
    host.disarmDeadline()
    state = null
    whole = false
    restoredUnconfirmed = false
    identity = Identity.Unknown
    durable = Seq.None
    baseGen++
    stop = Stop.Forbidden
    changes += Changes.Cleared
  }

  private fun prove(current: Attempt<S, V>) {
    val phase = current.phase as? Phase.Resuming ?: return
    val known = info ?: return
    val stored =
      when (val base = phase.base) {
        ResumeBase.Loading, ResumeBase.Proven -> return
        ResumeBase.Resident -> null
        is ResumeBase.Loaded -> base.stored
      }
    val basis = stored?.basis ?: basis()
    val mismatch = if (basis == null) BaseMismatch.Absent else basis.mismatch(known)
    if (mismatch != null) {
      askFresh(current, mismatch)
      return
    }
    if (stored != null) {
      state = stored.state
      baseGen++
      whole = true
      restoredUnconfirmed = true
      representation = stored.basis.representation
      receivedAtMs = stored.basis.receivedAtMs
      identity = Identity.Known(stored.basis.serverBuild, stored.basis.migration)
      changes += Changes.Restored
    }
    phase.base = ResumeBase.Proven
  }

  private fun tryComplete(current: Attempt<S, V>) {
    if (!current.marked && !isWholeWithoutMarker(current)) return
    when (val phase = current.phase) {
      Phase.Live -> return
      Phase.Replaced -> Unit
      Phase.AwaitingReplacement -> {
        host.report(StreamFault.Rejected("the stream completed without a base", null))
        resync(current)
        return
      }
      is Phase.Resuming -> {
        if (phase.base !== ResumeBase.Proven) return
        val held = phase.held
        for (index in held.indices) {
          apply(current, held[index])
          if (attempt !== current) return
        }
        val caughtUp = state
        if (caughtUp != null && !current.faulted && current.through > spec.cursor(caughtUp)) {
          val advanced = spec.withCursor(caughtUp, current.through)
          state = advanced
          progressed(advanced)
        }
      }
    }
    current.phase = Phase.Live
    if (!current.faulted) whole = true
    restoredUnconfirmed = false
    completions++
    changes += Changes.Completed
    host.disarmDeadline()
    ledger.completed(host.elapsedMs())
  }

  private fun isWholeWithoutMarker(current: Attempt<S, V>): Boolean {
    val known = info ?: return false
    return !spec.markerExpected(known) && current.batches > 0 && current.phase !is Phase.Resuming
  }

  private fun reject(current: Attempt<S, V>, rejected: Reduced.Rejected) {
    current.faulted = true
    if (whole) {
      whole = false
      changes += Changes.Basis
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

  private fun askFresh(current: Attempt<S, V>, mismatch: BaseMismatch) {
    host.report(StreamFault.BaseRefused(mismatch))
    current.handle.cancel()
    attempt = null
    dropBase()
    start()
  }

  /**
   * A catch-up resting on a base from disk that the host failed on a socket still up: that base, and
   * the state proven from it, is never offered again. It rests on that base from a cold start until
   * a catch-up completes, whichever socket the failing attempt runs on.
   */
  private fun dropStoredBaseOf(current: Attempt<S, V>) {
    if (current.phase !is Phase.Resuming || !(current.cold || restoredUnconfirmed)) return
    if (!whole) changes += Changes.Basis
    dropBase()
    host.storedBaseRefused()
  }

  private fun resync(current: Attempt<S, V>) {
    dropBase()
    retryAfterFault(current)
  }

  private fun dropBase() {
    durable = Seq.None
    restoredUnconfirmed = false
    baseGen++
    if (whole) {
      whole = false
      changes += Changes.Basis
    }
  }

  private fun retryAfterFault(current: Attempt<S, V>) {
    current.handle.cancel()
    attempt = null
    host.disarmDeadline()
    val delayMs = ledger.nextDelayMs(host.elapsedMs())
    if (delayMs == FaultLedger.GIVE_UP) {
      giveUp(null, "the stream keeps failing")
      return
    }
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
    stop = Stop.GaveUp(Freshness.Failed(reason))
    host.disarmDeadline()
    host.report(StreamFault.GaveUp(reason))
  }

  companion object {
    const val NO_SESSION = -1L
    private const val NO_RETRY = 0L
    private val PAUSED = Freshness.Stale(StaleReason.Paused)
    private val OFFLINE = Freshness.Stale(StaleReason.Offline)
    private val RETRYING = Freshness.Stale(StaleReason.Retrying)
    private val DIVERGED = Freshness.Stale(StaleReason.Diverged)
  }
}
