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

  class Rejected(val detail: String, val form: OptIn?, val resync: Boolean) : Reduced<Nothing>
}

internal fun interface ChunkDecoder<V> {
  fun decode(text: String, start: Int, end: Int, out: MutableList<V>)
}

internal interface StreamSpec<S : Any, V> {
  val key: StreamKey
  val stream: OptInStream
  val tag: String

  val schema: Int

  /** Whether the host's events alone keep a state right across an update of the host. Where a migration rewrites what the stream shows without an event, they do not. */
  val resumesAcrossBuilds: Boolean
    get() = false

  /** Whether [state] shows work the host can finish without an event, so events alone may leave it wrong. */
  fun mayEndUnseen(state: S): Boolean = false

  fun payload(after: Seq, optIns: OptInSet, eventLogId: String?): String

  fun eventLogId(value: V): String?

  fun decoder(): ChunkDecoder<V>

  fun classify(value: V): ValueKind

  fun isFastDelta(value: V): Boolean

  fun through(marker: V): Seq

  fun reduce(state: S?, value: V): Reduced<S>

  fun cursor(state: S): Seq

  fun withCursor(state: S, cursor: Seq): S

  fun owns(state: S): Boolean

  fun terminal(state: S): Boolean

  fun markerExpected(info: ServerInfo): Boolean
}

internal class StoredBase<S>(val basis: CacheBasis, val state: S)

@kotlin.OptIn(ExperimentalAtomicApi::class)
internal class AttemptIds {
  private val last = AtomicLong(0)

  fun next(): Long = last.incrementAndFetch()
}

internal interface SubscriptionHost {
  fun subscribe(attempt: Long, payload: String): StreamHandle

  fun loadBase(attempt: Long, baseGen: Long, seq: Seq)

  fun armDeadline(attempt: Long, afterMs: Long)

  fun disarmDeadline()

  fun retryLater(token: Long, afterMs: Long)

  fun report(fault: StreamFault)

  fun nowMs(): Long

  fun elapsedMs(): Long

  fun storedBaseRefused() = Unit

  /** Someone looks at the state, so it must be right and not only as new as the events say. */
  val isWatched: Boolean
    get() = false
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

    val Restored = Changes(4)
    val Freshness = Changes(8)

    val Terminal = Changes(16)
    val Completed = Changes(32)

    val Basis = Changes(64)

    val Amended = Changes(128)

    val Marked = Changes(256)

    val Cleared = Changes(512)
    val LogReplaced = Changes(1024)
  }
}

internal class Subscription<S : Any, V>(
  private val spec: StreamSpec<S, V>,
  private val host: SubscriptionHost,
  private val owner: Owner,
  private val forms: FormLedger,
  private val ids: AttemptIds,
  private val limits: StreamLimits,
) {
  var onApplied: ((S?, V) -> Unit)? = null

  private sealed interface Phase<out V> {
    data object AwaitingReplacement : Phase<Nothing>

    data object Replaced : Phase<Nothing>

    class Resuming<V>(var isBaseHere: Boolean) : Phase<V> {
      val held = ArrayList<V>()
    }

    data object Live : Phase<Nothing>
  }

  private class Attempt<V>(val id: Long, val after: Seq, val requested: OptInSet, var phase: Phase<V>, val cold: Boolean, val startedAtMs: Long) {
    lateinit var handle: StreamHandle
    var nextLog: String? = null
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

  /** The host the state came from. */
  private class Identity(val build: String, val migration: Int?)

  var state: S? = null
    private set

  var baseGen = 0L
    private set

  var completions = 0L
    private set

  val isStorable: Boolean
    get() = whole && identity != null && stop == null

  val isGone: Boolean
    get() = stop === Stop.Deleted || stop === Stop.Forbidden

  val isLive: Boolean
    get() = attempt?.phase === Phase.Live

  /** The session that gave this stream what it had, or on which it asks no more. */
  val servedOn: Long
    get() = if (stop != null || isLive) epoch else NO_SESSION

  val confirmedSession: SessionIdentity?
    get() = if (freshness == Freshness.Current) info?.identity else null

  val currentOn: Long
    get() = if (attempt?.phase === Phase.Live && whole) epoch else NO_SESSION

  val freshness: Freshness
    get() {
      stop?.let { return it.shown }
      val current = attempt
      return when {
        current != null ->
          when {
            current.phase !== Phase.Live || (whole && isDoubted) -> Freshness.Syncing
            whole -> Freshness.Current
            else -> DIVERGED
          }
        !wanted -> PAUSED
        epoch == NO_SESSION -> OFFLINE
        else -> RETRYING
      }
    }

  /** Whether the session may be dead, so nobody knows whether this is still what the host has. */
  var isDoubted = false

  private var whole = false
  private var identity: Identity? = null
  private var representation = OptInSet.None
  private var receivedAtMs = 0L
  private var epoch = NO_SESSION
  private var info: ServerInfo? = null
  private var wanted = false
  private var durable = Seq.None
  private var eventLogId: String? = null
  private var restoredUnconfirmed = false

  /** The state came from storage or from before an update of the host, and only events were added since. */
  private var isCarriedOver = false
  private var attempt: Attempt<V>? = null
  private var stop: Stop? = null
  private var retryToken = NO_RETRY
  private var changes = Changes.None
  private var taken: Freshness = PAUSED
  private var rejections = 0
  private var resyncedForRejections = false
  private var decodeFaultAt: Seq? = null
  private val ledger = FaultLedger(limits)

  fun basis(): CacheBasis? {
    val known = identity ?: return null
    if (state == null) return null
    return CacheBasis(owner, known.build, known.migration, representation, spec.schema, receivedAtMs, eventLogId)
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

  fun durable(seq: Seq, log: String? = null) {
    if (state != null || attempt != null) return
    durable = seq
    eventLogId = log
  }

  fun deleted() {
    if (!isGone) clear(Stop.Deleted)
  }

  fun forbidden() {
    if (stop == null) forbid()
  }

  fun attach(epoch: Long, info: ServerInfo) {
    if (this.epoch != epoch) {
      if (this.epoch != NO_SESSION) sessionGone()
      this.epoch = epoch
    }
    this.info = info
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

  /** What the next attempt would ask the host if it proves to be the one the state came from, or null when there will be none. */
  fun nextPayload(): String? {
    if (stop != null) return null
    val requested = forms.requested(spec.stream)
    return spec.payload(resumeFrom(state, requested, null), requested, eventLogId)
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
    if (phase.isBaseHere || gen != baseGen) return
    val mismatch =
      when {
        base == null -> failure ?: BaseMismatch.Absent
        !spec.owns(base.state) -> BaseMismatch.Resource
        spec.cursor(base.state) != current.after -> BaseMismatch.Sequence
        base.basis.eventLogId != eventLogId -> BaseMismatch.EventLog
        else -> base.basis.mismatch(owner, current.requested, spec.schema) ?: info?.let { otherBuild(base.basis, it) }
      }
    if (mismatch != null || base == null) {
      askFresh(current, mismatch ?: BaseMismatch.Absent)
      return
    }
    state = base.state
    baseGen++
    whole = true
    restoredUnconfirmed = true
    representation = base.basis.representation
    receivedAtMs = base.basis.receivedAtMs
    identity = info?.let { Identity(it.build, it.migration) }
    isCarriedOver = true
    changes += Changes.Restored
    phase.isBaseHere = true
    tryComplete(current)
  }

  fun deadline(attemptId: Long) {
    val current = current(attemptId) ?: return
    if (current.phase === Phase.Live) return
    val leftMs = minOf(current.handle.heardAtMs + limits.progressMs, current.startedAtMs + limits.longestMs) - host.elapsedMs()
    if (leftMs > 0) {
      host.armDeadline(current.id, leftMs)
      return
    }
    host.report(StreamFault.Stalled)
    dropStoredBaseOf(current)
    retryAfterFault(current)
  }

  fun retry(token: Long) {
    if (token != retryToken) return
    retryToken = NO_RETRY
    start()
  }

  fun refresh() {
    val current = attempt ?: return
    if (current.phase !== Phase.Live) return
    current.handle.cancel()
    attempt = null
    start()
  }

  fun amend(gen: Long, next: S, kind: Changes): Boolean {
    if (stop != null || gen != baseGen || state == null) return false
    state = next
    changes += kind
    return true
  }

  /** Asks for the whole state when the one held may be wrong in a way no event tells. It stays in place until the answer replaces it. */
  fun watched() {
    if (attempt?.phase === Phase.Live && mayBeWrongUnseen()) rewindow()
  }

  private fun mayBeWrongUnseen(): Boolean = isCarriedOver && state?.let(spec::mayEndUnseen) == true

  fun recoverIfDiverged(): Boolean {
    if (freshness != DIVERGED) return false
    rewindow()
    return true
  }

  fun rewindow() {
    val current = attempt
    dropBase()
    if (current == null) return
    current.handle.cancel()
    attempt = null
    start()
  }

  fun renew() {
    if (stop !is Stop.GaveUp) return
    stop = null
    start()
  }

  fun isOn(attemptId: Long): Boolean = attempt?.id == attemptId

  private fun current(attemptId: Long): Attempt<V>? = attempt?.takeIf { it.id == attemptId }

  private fun sessionGone() {
    epoch = NO_SESSION
    isDoubted = false
    info = null
    attempt = null
    retryToken = NO_RETRY
    rejections = 0
    resyncedForRejections = false
    if (stop is Stop.GaveUp) stop = null
    host.disarmDeadline()
  }

  private fun start() {
    if (!wanted || epoch == NO_SESSION || attempt != null || stop != null) return
    val held = state
    val requested = forms.requested(spec.stream)
    val known = info
    val after = resumeFrom(held, requested, known)
    val next = Attempt<V>(ids.next(), after, requested, Phase.AwaitingReplacement, cold = held == null && after.isKnown, host.elapsedMs())
    if (next.after.isKnown) next.phase = Phase.Resuming(isBaseHere = held != null)
    if (next.after.isKnown && held != null && known != null) carryOverTo(known)
    attempt = next
    next.handle = host.subscribe(next.id, spec.payload(next.after, requested, eventLogId))
    if (attempt !== next) return
    host.armDeadline(next.id, limits.progressMs)
    if (held == null && next.after.isKnown) host.loadBase(next.id, baseGen, next.after)
  }

  private fun resumeFrom(held: S?, requested: OptInSet, known: ServerInfo?): Seq {
    if (known != null && !spec.markerExpected(known)) return Seq.None
    if (held == null) return durable
    val basis = basis()
    val resumable = whole && basis != null && basis.mismatch(owner, requested, spec.schema) == null && (known == null || otherBuild(basis, known) == null)
    return if (resumable) spec.cursor(held) else Seq.None
  }

  private fun accept(current: Attempt<V>, value: V) {
    when (spec.classify(value)) {
      ValueKind.Delta ->
        when (val phase = current.phase) {
          Phase.Live, Phase.Replaced -> apply(current, value)
          is Phase.Resuming -> hold(current, phase, value)
          Phase.AwaitingReplacement -> reject(current, Reduced.Rejected("an event arrived before the snapshot of a fresh stream", null, resync = false))
        }
      ValueKind.Marker -> {
        val log = spec.eventLogId(value)
        if (current.phase is Phase.Resuming && eventLogId == null && log != null) {
          askFresh(current, BaseMismatch.EventLog)
          return
        }
        if (current.phase === Phase.Live) {
          adoptMarkerLog(current, log)
          return
        }
        current.nextLog = log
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

  private fun hold(current: Attempt<V>, phase: Phase.Resuming<V>, value: V) {
    if (phase.held.size >= limits.maxHeld) {
      host.report(StreamFault.Overflow(phase.held.size.toLong()))
      resync(current)
      return
    }
    phase.held += value
  }

  private fun adopt(current: Attempt<V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        onApplied?.invoke(state, value)
        val log = spec.eventLogId(value) ?: eventLogId.takeIf { current.phase is Phase.Resuming }
        if (log != eventLogId && (state != null || durable.isKnown || eventLogId != null)) changes += Changes.LogReplaced
        state = reduced.state
        baseGen++
        eventLogId = log
        representation = current.requested
        receivedAtMs = host.nowMs()
        restoredUnconfirmed = false
        isCarriedOver = false
        identity = info?.let { Identity(it.build, it.migration) }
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

  private fun apply(current: Attempt<V>, value: V) {
    when (val reduced = spec.reduce(state, value)) {
      is Reduced.Applied -> {
        onApplied?.invoke(state, value)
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

  private fun freshRequired(current: Attempt<V>) {
    if (current.phase is Phase.Resuming) askFresh(current, BaseMismatch.Sequence)
    else reject(current, Reduced.Rejected("the host asked a fresh stream to start again", null, resync = false))
  }

  private fun endIfTerminal(current: Attempt<V>, next: S) {
    if (!spec.terminal(next)) return
    current.handle.cancel()
    attempt = null
    host.disarmDeadline()
    whole = false
    baseGen++
    stop = Stop.Deleted
    changes += Changes.Terminal
  }

  private fun forbid() = clear(Stop.Forbidden)

  private fun clear(reason: Stop) {
    attempt?.handle?.cancel()
    attempt = null
    retryToken = NO_RETRY
    host.disarmDeadline()
    state = null
    whole = false
    restoredUnconfirmed = false
    identity = null
    durable = Seq.None
    baseGen++
    stop = reason
    changes += if (reason == Stop.Deleted) Changes.Terminal else Changes.Cleared
  }

  /** The state held goes on with [known], which may have been updated since. */
  private fun carryOverTo(known: ServerInfo) {
    if (basis()?.mismatch(known) == null) return
    isCarriedOver = true
    identity = Identity(known.build, known.migration)
  }

  private fun otherBuild(basis: CacheBasis, known: ServerInfo): BaseMismatch? = if (spec.resumesAcrossBuilds) null else basis.mismatch(known)

  private fun tryComplete(current: Attempt<V>) {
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
        if (!phase.isBaseHere) return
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
        if (host.isWatched && mayBeWrongUnseen()) {
          rewindow()
          return
        }
      }
    }
    adoptMarkerLog(current, current.nextLog)
    current.phase = Phase.Live
    current.handle.caughtUp()
    if (!current.faulted) whole = true
    restoredUnconfirmed = false
    completions++
    changes += Changes.Completed
    host.disarmDeadline()
    ledger.completed(host.elapsedMs())
  }

  private fun adoptMarkerLog(current: Attempt<V>, log: String?) {
    if (current.faulted || log == null || log == eventLogId) return
    if (current.phase === Phase.Replaced && eventLogId != null) changes += Changes.LogReplaced
    eventLogId = log
    baseGen++
    changes += Changes.Amended
  }

  private fun isWholeWithoutMarker(current: Attempt<V>): Boolean {
    val known = info ?: return false
    return !spec.markerExpected(known) && current.batches > 0 && current.phase !is Phase.Resuming
  }

  private fun reject(current: Attempt<V>, rejected: Reduced.Rejected) {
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

  private fun askFresh(current: Attempt<V>, mismatch: BaseMismatch) {
    host.report(StreamFault.BaseRefused(mismatch))
    current.handle.cancel()
    attempt = null
    dropBase()
    start()
  }

  private fun dropStoredBaseOf(current: Attempt<V>) {
    if (current.phase !is Phase.Resuming || !(current.cold || restoredUnconfirmed)) return
    if (!whole) changes += Changes.Basis
    dropBase()
    host.storedBaseRefused()
  }

  private fun resync(current: Attempt<V>) {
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

  private fun retryAfterFault(current: Attempt<V>) {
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

  private fun giveUp(current: Attempt<V>?, reason: String) {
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
