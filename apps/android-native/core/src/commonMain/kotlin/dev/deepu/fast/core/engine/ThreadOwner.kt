package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.Operations
import dev.deepu.fast.core.present.PresentStep
import dev.deepu.fast.core.present.ProjectLabel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.ThreadFamily
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadPresenter
import dev.deepu.fast.core.present.VisitProof
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.ControlKey
import dev.deepu.fast.core.outbox.ControlResult
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.Seen
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.CacheChange
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.StoredPaint
import dev.deepu.fast.core.reduce.Rejection
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.wire.ThreadStreamCodec
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface ThreadMessage {
  class Opened(val lease: Long) : ThreadMessage

  class Closed(val visit: Long) : ThreadMessage

  data object Refused : ThreadMessage

  class PaintLoaded(val paint: Paint?) : ThreadMessage

  class PaintPrepared(val prepared: PreparedPaint) : ThreadMessage

  class BaseLoaded(val ask: BaseAsk, val base: StoredBase<ThreadState>?, val failure: BaseMismatch?) : ThreadMessage

  class Submit(val operation: OperationId, val intent: ThreadIntent, val reply: CompletableDeferred<IntentResult>) : ThreadMessage

  class ControlAnswered(val key: ControlKey, val operation: OperationId, val kind: ActionKind, val result: ControlResult?) : ThreadMessage

  data object LoadOlder : ThreadMessage

  class FillLoaded(val gen: Long, val cursor: String, val page: HistoryPage, val chars: Int) : ThreadMessage

  class FillFailed(val gen: Long, val cursor: String, val reason: String, val form: OptIn?) : ThreadMessage

  class Settled(val mark: Long) : ThreadMessage

  class Encoded(val bytes: Long, val failure: Exception?) : ThreadMessage

  data object Flush : ThreadMessage

  data object WriteLost : ThreadMessage

  class AskAgain(val listed: Seq) : ThreadMessage

  class Trim(val targetBytes: Long) : ThreadMessage

  data object TrimPresentation : ThreadMessage

  data object CreditRefill : ThreadMessage

  class Receipts(val receipts: Map<OperationId, Receipt>) : ThreadMessage

  class Retire(val stored: CompletableDeferred<Unit>?, val unwritten: Unwritten) : ThreadMessage

  data object Present : ThreadMessage

  class Presented(val revision: Long, val proof: VisitProof?, val visible: StillVisible, val front: Long, val lease: Long) : ThreadMessage

  class Visited(val request: VisitRequest, val left: Boolean) : ThreadMessage

  data object LeaveUnread : ThreadMessage

  class Front(val epoch: Long) : ThreadMessage

  class Viewport(val first: String, val last: String) : ThreadMessage

  class Folds(val toggled: Set<String>) : ThreadMessage

  class Parsed(val key: String, val source: TextChunks, val doc: StreamingMarkdown?) : ThreadMessage

  class Project(val label: ProjectLabel?) : ThreadMessage

  class Family(val family: ThreadFamily) : ThreadMessage

  data object Retained : ThreadMessage

  class SendDropped(val operation: OperationId, val refusal: Refusal?) : ThreadMessage
}

@kotlin.jvm.JvmInline
private value class VisitLeases(val bits: Long) {
  val open: Int
    get() = bits.toInt()

  val visit: Long
    get() = bits ushr VISIT_SHIFT

  val visitOfANewRefusal: Long
    get() = if (open > 0) visit else visit + 1

  fun leased() = VisitLeases(if (open == 0) ((visit + 1) shl VISIT_SHIFT) + 1 else bits + 1)

  fun released() = VisitLeases(bits - 1)

  companion object {
    const val VISIT_SHIFT = 32
    val NONE = VisitLeases(0)
    val RETIRED = VisitLeases(-1)
  }
}

private class VisitRefusal(val visit: Long, val model: OperationModel)

/** What a stored thread shows before its host answers. [base] is there when that is the whole thread, so nothing has to be read again to resume it. */
internal class Paint(val state: ThreadState, val base: StoredBase<ThreadState>?) {
  companion object {
    fun decode(stored: StoredPaint): Paint {
      val state = ModelBlobs.thread.decode(stored.state)
      return Paint(state, stored.base?.let { StoredBase(ModelBlobs.basis.decode(it.basis), state) })
    }
  }
}

internal class BaseAsk(val attempt: Long, val gen: Long, val seq: Seq)

internal class PreparedPaint(
  val paint: Paint,
  val freshness: Freshness,
  val project: ProjectLabel?,
  val family: ThreadFamily,
  val receipts: List<Receipt>,
  val modelOwner: Any,
  val presenter: ThreadPresenter,
  val model: ThreadModel,
  val needsLane: Boolean,
)

@kotlin.OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
internal class ThreadOwner(
  val thread: ThreadId,
  parts: EngineParts,
  private val outbox: Outbox,
  initialProject: ProjectLabel? = null,
  initialFamily: ThreadFamily = ThreadFamily.None,
  private val initialFreshness: Freshness = Freshness.Stale(StaleReason.Paused),
  initialPaint: PreparedPaint? = null,
  sharedModelOwner: Any? = null,
) :
  StreamActor<ThreadState, ThreadStreamValue, ThreadMessage>(ThreadSpec(thread), parts) {
  private val leases = AtomicLong(VisitLeases.NONE.bits)
  private val viewed = AtomicBoolean(false)
  private val published =
    MutableStateFlow(
      if (initialPaint != null) ThreadView(1, initialPaint.paint.state, ViewSource.Paint, initialPaint.freshness, emptyMap(), Subscription.NO_SESSION)
      else ThreadView(0, null, ViewSource.Live, Freshness.Stale(StaleReason.Paused), emptyMap(), Subscription.NO_SESSION)
    )
  val view: StateFlow<ThreadView> = published.asStateFlow()

  val modelOwner = initialPaint?.modelOwner ?: sharedModelOwner ?: Any()
  private val models = MutableStateFlow(initialPaint?.model ?: ThreadPresenter.opening(modelOwner))
  val model: StateFlow<ThreadModel> = models.asStateFlow()
  private var presenter: ThreadPresenter? = initialPaint?.presenter
  private var allFast = true
  private var presentAsked = false
  private var paintArrived = false
  private var attachedOnce = false
  private var project: ProjectLabel? = initialPaint?.project ?: initialProject
  private var family: ThreadFamily = initialPaint?.family ?: initialFamily
  private var threadReceipts: List<Receipt> = initialPaint?.receipts ?: emptyList()
  private var visitRefusals: List<VisitRefusal> = emptyList()
  private var refusals: List<OperationModel> = emptyList()
  private var presentedBytes = 0L

  private val controls = ControlFollowUp(thread, parts.grant)
  private val visits = Visits(thread, parts.visitMarks, { parts.front().epoch }, { subscription.currentOn }, { subscription.state?.meta?.lastVisitedAt ?: Timestamp.None }) { request -> parts.toEngine(EngineMessage.Visit(this, request)) }
  private val writes = WriteBehind(thread, parts, subscription, { mark -> postLater(parts.bounds.settleMs, ThreadMessage.Settled(mark)) }) { bytes, failure -> post(ThreadMessage.Encoded(bytes, failure)) }
  private var revision = if (initialPaint != null) 1L else 0L
  private var paint: Paint? = initialPaint?.paint
  private val paintAsked = AtomicBoolean(initialPaint != null)
  private var paintAnswered = initialPaint != null
  private var baseAsked: BaseAsk? = null
  private var changed = false
  private var checkControls = false
  private var fillCursor: String? = null
  private var fillGen = 0L
  private var turnChars = 0L
  private var approxBytes = 0L
  private var reportedBytes = 0L
  private var awaitingEcho: List<String> = emptyList()
  private var flushAsked = false
  private var creditRefill: Job? = null

  init {
    if (initialPaint != null) {
      initialPaint.presenter.lane = { ask -> fetch({ ThreadMessage.Parsed(ask.key, ask.source, null) }) { ThreadMessage.Parsed(ask.key, ask.source, StreamingParser.parse(ask.source)) } }
      if (initialPaint.needsLane) initialPaint.presenter.requestWindowApply()
    }
  }

  val isLeased: Boolean
    get() = VisitLeases(leases.load()).open > 0

  val presenterWork: Pair<Long, Long>
    get() = presenter?.let { it.derives to it.patches } ?: (0L to 0L)

  val isViewed: Boolean
    get() = viewed.load()

  val markdownBytes: Long
    get() = presenter?.window?.bytes ?: 0L

  internal val presenterLookupCount: Int
    get() = presenter?.lookupCount ?: 0

  fun markViewed() {
    viewed.store(true)
  }

  fun tryLease(): Boolean {
    while (true) {
      val held = VisitLeases(leases.load())
      if (held.open < 0) return false
      if (leases.compareAndSet(held.bits, held.leased().bits)) return true
    }
  }

  fun unlease() {
    while (true) {
      val held = VisitLeases(leases.load())
      val next = held.released()
      if (!leases.compareAndSet(held.bits, next.bits)) continue
      if (next.open == 0) post(ThreadMessage.Closed(next.visit))
      return
    }
  }

  fun tryRetire(): Boolean {
    while (true) {
      val held = VisitLeases(leases.load())
      if (held.open != 0) return false
      if (leases.compareAndSet(held.bits, VisitLeases.RETIRED.bits)) return true
    }
  }

  fun opened(lease: Long) {
    post(ThreadMessage.Opened(lease))
  }

  fun preloadPaint() {
    if (paintAsked.compareAndSet(false, true)) {
      parts.storage.cache.readPaintAsync(parts.owner, thread, actorScope, parts.onError, Paint::decode) { post(ThreadMessage.PaintLoaded(it)) }
    }
  }

  fun markPaintAsked() {
    paintAsked.store(true)
  }

  fun deliverPaint(paint: Paint?) {
    deliverOffMain(ThreadMessage.PaintLoaded(paint))
  }

  fun deliverPreparedPaint(prepared: PreparedPaint) {
    deliverOffMain(ThreadMessage.PaintPrepared(prepared))
  }

  override fun onAttached() {
    attachedOnce = true
  }

  fun refused() {
    post(ThreadMessage.Refused)
  }

  fun submit(operation: OperationId, intent: ThreadIntent): Deferred<IntentResult> {
    val reply = CompletableDeferred<IntentResult>()
    post(ThreadMessage.Submit(operation, intent, reply))
    return reply
  }

  fun freshOperation(): OperationId = OperationId(outbox.freshId())

  fun unsent(operation: OperationId, refusal: Refusal) {
    post(ThreadMessage.SendDropped(operation, refusal))
  }

  fun loadOlder() {
    post(ThreadMessage.LoadOlder)
  }

  fun flush() {
    post(ThreadMessage.Flush)
  }

  fun writeLost() {
    post(ThreadMessage.WriteLost)
  }

  fun askAgain(listed: Seq) {
    post(ThreadMessage.AskAgain(listed))
  }

  fun trim(targetBytes: Long) {
    post(ThreadMessage.Trim(targetBytes))
  }

  fun trimPresentation() {
    post(ThreadMessage.TrimPresentation)
  }

  fun receipts(receipts: Map<OperationId, Receipt>) {
    post(ThreadMessage.Receipts(receipts))
  }

  fun presented(revision: Long, proof: VisitProof?, visible: StillVisible, front: Long, lease: Long) {
    post(ThreadMessage.Presented(revision, proof, visible, front, lease))
  }

  fun visited(request: VisitRequest, left: Boolean) {
    post(ThreadMessage.Visited(request, left))
  }

  fun leaveUnread() {
    post(ThreadMessage.LeaveUnread)
  }

  fun cameToFront(epoch: Long) {
    post(ThreadMessage.Front(epoch))
  }

  fun viewport(first: String, last: String) {
    post(ThreadMessage.Viewport(first, last))
  }

  fun folds(toggled: Set<String>) {
    post(ThreadMessage.Folds(toggled))
  }

  fun project(label: ProjectLabel?) {
    post(ThreadMessage.Project(label))
  }

  fun family(family: ThreadFamily) {
    post(ThreadMessage.Family(family))
  }

  fun retained() {
    post(ThreadMessage.Retained)
  }

  fun retire(stored: CompletableDeferred<Unit>?, unwritten: Unwritten) {
    post(ThreadMessage.Retire(stored, unwritten))
  }

  override fun receive(message: ThreadMessage) {
    when (message) {
      is ThreadMessage.Opened -> {
        subscription.renew()
        subscription.watched()
        if (subscription.state == null && subscription.freshness != Freshness.Forbidden) preloadPaint()
        visits.opened(message.lease)
        val held = presenter ?: newPresenter()
        held.leased(published.value.state)
      }
      ThreadMessage.Present -> presentAsked = false
      is ThreadMessage.Presented -> {
        creditRefill?.cancel()
        creditRefill = null
        presenter?.presented(message.revision)
        visits.presented(message.proof, message.visible, message.front, message.lease)
      }
      is ThreadMessage.Visited -> visits.visited(message.request, message.left)
      ThreadMessage.LeaveUnread -> visits.leaveUnread()
      is ThreadMessage.Front -> {
        visits.cameToFront(message.epoch)
        presenter?.cameToFront()
      }
      is ThreadMessage.Viewport -> if (isLeased) presenter?.viewport(message.first, message.last, published.value.state)
      is ThreadMessage.Folds -> presenter?.folds(message.toggled)
      is ThreadMessage.Parsed -> {
        val held = presenter
        if (held != null) {
          publish(held.parsed(message.key, message.source, message.doc, published.value, isLeased))
          if (isLeased) reportPresentedBytes(held, force = false)
        }
      }
      is ThreadMessage.Project ->
        if (message.label != project) {
          project = message.label
          presenter?.invalidate()
        }
      is ThreadMessage.Family ->
        if (message.family != family) {
          family = message.family
          presenter?.invalidate()
        }
      is ThreadMessage.Closed -> if (visitRefusals.any { it.visit <= message.visit }) showRefusals(visitRefusals.filter { it.visit > message.visit })
      ThreadMessage.Retained ->
        if (!isLeased) {
          val held = presenter
          if (held != null) {
            publish(held.retain())
            reportPresentedBytes(held, force = true)
          }
          visits.reset()
        }
      is ThreadMessage.SendDropped -> {
        presenter?.submitted(message.operation)
        message.refusal?.let { refused(message.operation, ActionKind.Send, it) }
      }
      ThreadMessage.Refused -> subscription.forbidden()
      is ThreadMessage.PaintLoaded -> {
        showPaint(message.paint)
        paintAnswered()
      }
      is ThreadMessage.PaintPrepared -> {
        adoptPrepared(message.prepared)
        paintAnswered()
      }
      is ThreadMessage.BaseLoaded -> {
        if (message.failure == BaseMismatch.Unreadable || message.failure == BaseMismatch.Resource) parts.toEngine(EngineMessage.BaseUnusable(thread))
        subscription.baseLoaded(message.ask.attempt, message.ask.gen, message.base, message.failure)
      }
      is ThreadMessage.Submit -> submit(message.operation, message.intent, message.reply)
      is ThreadMessage.ControlAnswered -> {
        controls.answered(message.key, message.operation, message.result)
        if (message.result !is ControlResult.Stored) presenter?.controlAnswered(message.operation)
        if (message.result == null) refused(message.operation, message.kind, Refusal.Storage)
      }
      ThreadMessage.LoadOlder -> loadOlder(subscription.state)
      is ThreadMessage.FillLoaded -> fillLoaded(message)
      is ThreadMessage.FillFailed -> fillFailed(message)
      is ThreadMessage.Settled -> writes.settled(message.mark)
      is ThreadMessage.Encoded -> encoded(message)
      ThreadMessage.Flush -> flushAsked = true
      ThreadMessage.WriteLost -> writes.lost()
      is ThreadMessage.AskAgain -> askAgain(message.listed, subscription.state)
      is ThreadMessage.Trim -> trim(message.targetBytes, subscription.state)
      ThreadMessage.TrimPresentation -> {
        val held = presenter
        if (held != null) {
          publish(held.trimCaches())
          reportPresentedBytes(held, force = true)
        }
      }
      ThreadMessage.CreditRefill -> {
        creditRefill = null
        presenter?.refillCredit()
      }
      is ThreadMessage.Receipts -> followReceipts(message.receipts)
      is ThreadMessage.Retire -> endAfterTurn(message)
    }
  }

  override fun finish(message: ThreadMessage) {
    if (message !is ThreadMessage.Retire) return
    creditRefill?.cancel()
    creditRefill = null
    publish(ThreadPresenter.ended(models.value))
    dropStream()
    if (message.unwritten == Unwritten.Drop) writes.dropped()
    writes.last(message.stored)
  }

  override fun undelivered(message: ThreadMessage, cause: Throwable?) {
    when (message) {
      is ThreadMessage.Submit -> if (cause == null) message.reply.complete(IntentResult.Refused(Refusal.NotCurrent)) else message.reply.completeExceptionally(cause)
      is ThreadMessage.Retire -> message.stored?.complete(Unit)
      else -> Unit
    }
  }

  override fun received(values: List<ThreadStreamValue>, chars: Int) {
    turnChars += chars
    val held = presenter
    if (held != null && values.isNotEmpty()) {
      if (!isLeased) {
        allFast = false
        held.invalidate()
      } else {
        val items = subscription.state?.items
        for (index in values.indices) {
          val value = values[index]
          if (!spec.isFastDelta(value)) allFast = false
          else if (items != null) held.note(value as ThreadStreamValue.TextDelta, items)
          else held.invalidate()
        }
      }
    }
    if (!checkControls && !controls.isEmpty) {
      for (index in values.indices) {
        if (values[index] !is ThreadStreamValue.TextDelta) {
          checkControls = true
          break
        }
      }
    }
  }

  override fun turnEnded(changes: Changes, inPlace: Boolean) {
    if (changes.any(Changes.Terminal)) {
      paint = null
      writes.dropped()
      parts.toEngine(EngineMessage.Write(CacheChange.ThreadDeleted(parts.owner, thread, parts.storage.cacheRevisions.next()), Seq.None))
    }
    if (changes.any(Changes.Cleared)) {
      paint = null
      writes.dropped()
      presentedBytes = 0L
      measured(0)
      parts.toEngine(EngineMessage.Forbidden(thread))
    }
    if (changes.any(Changes.Content + Changes.Restored)) paint = null
    if (changes.any(Changes.Restored + Changes.Replaced)) {
      subscription.state?.let { measured(HeapCost.stateBytes(it)) }
    } else if (changes.any(Changes.Content)) {
      grew(turnChars * HEAP_PER_WIRE_CHAR)
    }
    if (changes.any(Changes.Content) && awaitingEcho.isNotEmpty()) checkEchoes()
    if (changes.any(Changes.Content)) visits.stateChanged()
    if (changes.any(Changes.Content + Changes.Amended)) writes.moved() else if (changes.any(Changes.Completed + Changes.Basis)) writes.retry()
    turnChars = 0
    if (changes.any(CONTROL_CHANGES)) checkControls = true
    val freshness = subscription.freshness
    if (checkControls && (freshness == Freshness.Current || freshness == Freshness.Deleted)) {
      checkControls = false
      if (!controls.isEmpty && controls.resolve(subscription.state, freshness, subscription.completions, outbox::superseded)) changed = true
    }
    var presentChanges = changes
    if (!changes.isEmpty || changed) {
      changed = false
      val live = subscription.state
      val nextState = live ?: paint?.state
      val nextSource = if (live == null && paint != null) ViewSource.Paint else ViewSource.Live
      val nextFreshness = effectiveFreshness()
      val prev = published.value
      if (prev.state === nextState && prev.source == nextSource && prev.freshness == nextFreshness && prev.controls === controls.outcomes && prev.currentOn == subscription.currentOn) {
        if (presentChanges == Changes.Freshness) presentChanges = Changes.None
      } else {
        published.value = ThreadView(++revision, nextState, nextSource, nextFreshness, controls.outcomes, subscription.currentOn)
      }
      if (changes.any(Changes.Freshness + Changes.Terminal + Changes.Cleared) && subscription.freshness != Freshness.Syncing) outbox.recheck()
    }
    if (changes.any(Changes.Completed + Changes.Freshness) && freshness != Freshness.Syncing) parts.toEngine(EngineMessage.Answered(this))
    present(presentChanges, inPlace)
    if (flushAsked) {
      flushAsked = false
      writes.flush()
    }
  }

  private fun present(changes: Changes, inPlace: Boolean) {
    val paintJustShown = paintArrived
    paintArrived = false
    val held = presenter ?: return
    val fast = allFast
    allFast = true
    when (val step = held.turn(published.value, changes, fast, inPlace && !paintJustShown, isLeased, threadReceipts, project, refusals, family)) {
      is PresentStep.Publish -> {
        publish(step.model)
        reportPresentedBytes(held, force = false)
      }
      PresentStep.DeferToPool -> if (!presentAsked) presentAsked = post(ThreadMessage.Present)
      PresentStep.Unchanged -> Unit
    }
    if (isLeased && held.isCreditBlocked && parts.bounds.creditRefillMs > 0) {
      if (creditRefill == null) {
        if (inPlace) {
          if (!presentAsked) presentAsked = post(ThreadMessage.Present)
        } else {
          creditRefill = postLater(parts.bounds.creditRefillMs, ThreadMessage.CreditRefill)
        }
      }
    } else if (creditRefill != null) {
      creditRefill?.cancel()
      creditRefill = null
    }
  }

  private fun reportPresentedBytes(held: ThreadPresenter, force: Boolean) {
    val bytes = HeapCost.presentedBytes(held)
    if (force || kotlin.math.abs(bytes - presentedBytes) >= REPORT_GROWTH_BYTES) {
      if (bytes != presentedBytes) {
        presentedBytes = bytes
        measured(approxBytes)
      }
    }
  }

  private fun publish(model: ThreadModel?) {
    if (model != null && model !== models.value) models.value = model
  }

  private fun newPresenter(): ThreadPresenter {
    val created = ThreadPresenter(modelOwner, parts.bounds.unpresentedPatches, parts.bounds.inlineOpenBlockChars, parts.grant)
    created.lane = { ask -> fetch({ ThreadMessage.Parsed(ask.key, ask.source, null) }) { ThreadMessage.Parsed(ask.key, ask.source, StreamingParser.parse(ask.source)) } }
    presenter = created
    return created
  }

  override val isWatched: Boolean
    get() = isLeased

  override fun storedBaseRefused() = parts.toEngine(EngineMessage.BaseUnusable(thread))

  override fun loadBase(attempt: Long, baseGen: Long, seq: Seq) {
    val ask = BaseAsk(attempt, baseGen, seq)
    if (paintAsked.load() && !paintAnswered) baseAsked = ask else giveBase(ask)
  }

  private fun paintAnswered() {
    paintAnswered = true
    baseAsked?.let(::giveBase)
    baseAsked = null
  }

  private fun giveBase(ask: BaseAsk) {
    val shown = paint?.base?.takeIf { it.state.cursor == ask.seq }
    if (shown != null) subscription.baseLoaded(ask.attempt, ask.gen, shown, null) else readBase(ask)
  }

  private fun readBase(ask: BaseAsk) =
    fetch({ failure ->
      if (failure !is BlobFormatException) parts.onError(failure)
      ThreadMessage.BaseLoaded(ask, null, if (failure is BlobFormatException) BaseMismatch.Unreadable else BaseMismatch.Absent)
    }) {
      val stored = parts.storage.cache.resumeBase(parts.owner, thread) ?: return@fetch ThreadMessage.BaseLoaded(ask, null, BaseMismatch.Absent)
      val state = ModelBlobs.thread.decode(stored.resume)
      if (state.meta.id == thread) ThreadMessage.BaseLoaded(ask, StoredBase(ModelBlobs.basis.decode(stored.basis), state), null)
      else ThreadMessage.BaseLoaded(ask, null, BaseMismatch.Resource)
    }

  private fun effectiveFreshness(): Freshness {
    val sub = subscription.freshness
    return if (subscription.state == null && paint != null && isLeased && !attachedOnce && sub == Freshness.Stale(StaleReason.Paused)) initialFreshness else sub
  }

  private fun adoptPrepared(prepared: PreparedPaint) {
    if (prepared.paint.state.meta.id != thread || subscription.state != null || subscription.isGone) return
    if (presenter != null || !isLeased || project != prepared.project || family != prepared.family || threadReceipts != prepared.receipts || prepared.modelOwner !== modelOwner) {
      showPaint(prepared.paint)
      return
    }
    paint = prepared.paint
    val freshness = effectiveFreshness()
    if (freshness != prepared.freshness) {
      changed = true
      paintArrived = true
      newPresenter().leased(prepared.paint.state)
      return
    }
    prepared.presenter.lane = { ask -> fetch({ ThreadMessage.Parsed(ask.key, ask.source, null) }) { ThreadMessage.Parsed(ask.key, ask.source, StreamingParser.parse(ask.source)) } }
    presenter = prepared.presenter
    if (prepared.needsLane) prepared.presenter.requestWindowApply()
    published.value = ThreadView(++revision, prepared.paint.state, ViewSource.Paint, freshness, controls.outcomes, subscription.currentOn)
    publish(prepared.model)
    reportPresentedBytes(prepared.presenter, force = false)
  }

  private fun showPaint(stored: Paint?) {
    if (stored == null || stored.state.meta.id != thread || subscription.state != null || subscription.isGone) return
    paint = stored
    changed = true
    paintArrived = true
    if (isLeased && presenter == null) newPresenter().leased(stored.state)
  }

  private fun submit(operation: OperationId, intent: ThreadIntent, reply: CompletableDeferred<IntentResult>) {
    if (intent is ThreadIntent.Discard) return discard(intent.operation, reply)
    val state = subscription.state
    val freshness = subscription.freshness
    val refusal = ThreadIntents.refusal(intent, state, freshness, parts.grant)
    subscription.recoverIfDiverged()
    if (refusal != null) {
      ThreadIntents.kindOf(intent)?.let { kind -> refused(operation, kind, refusal) }
      reply.complete(IntentResult.Refused(refusal))
      return
    }
    when (intent) {
      is ThreadIntent.Send -> {
        val messageId = intent.messageId ?: outbox.freshId()
        val command = MessageCommand(thread, intent.text, intent.attachments, intent.mode)
        presenter?.submitting(operation, CommandWire.shown(command, messageId, parts.nowMs()))
        val stored = outbox.send(operation, messageId, command, intent.draftRevision, intent.remainder, intent.pausedSeen)
        stored.invokeOnCompletion { failure ->
          val refusal =
            if (failure != null) Refusal.Storage
            else when (stored.getCompleted()) {
              is SubmitResult.Submitted -> return@invokeOnCompletion
              is SubmitResult.Duplicate -> null
              SubmitResult.Stale -> Refusal.StaleDraft
              SubmitResult.NotRegistered -> Refusal.Unpaired
            }
          post(ThreadMessage.SendDropped(operation, refusal))
        }
        stored.answer(reply, IntentResult::Sent)
        parts.toEngine(EngineMessage.Hurry(this))
      }
      is ThreadIntent.Retry -> retry(intent, state, freshness, reply)
      else -> control(operation, checkNotNull(ThreadIntents.command(intent, thread)), ThreadIntents.shown(intent), ThreadIntents.seen(intent), reply)
    }
  }

  private fun refused(operation: OperationId, kind: ActionKind, refusal: Refusal) {
    val visit = VisitLeases(leases.load()).visitOfANewRefusal
    showRefusals((visitRefusals + VisitRefusal(visit, Operations.refused(operation, kind, refusal))).takeLast(MAX_REFUSALS))
  }

  private fun showRefusals(next: List<VisitRefusal>) {
    visitRefusals = next
    refusals = next.map { it.model }
    presenter?.invalidate()
  }

  private fun discard(seen: OperationModel, reply: CompletableDeferred<IntentResult>) {
    val operation = seen.id
    if (refusals.any { it.id == operation }) {
      showRefusals(visitRefusals.filter { it.model.id != operation })
      reply.complete(IntentResult.Issued(operation))
      return
    }
    val receipt = outbox.receipts.value[operation]
    if (receipt == null || receipt.thread != thread) {
      reply.complete(IntentResult.UnknownOperation)
      return
    }
    outbox.discard(Seen(operation, seen.attempt)).answer(reply) { dropped -> if (dropped) IntentResult.Issued(operation) else IntentResult.UnknownOperation }
  }

  private fun control(operation: OperationId, command: ControlCommand, shown: RequestShown?, seen: OperationModel?, reply: CompletableDeferred<IntentResult>) {
    val key = ControlKey.of(command)
    val holder = controls.holder(key)
    val same = holder is Holder.Known && holder.kind.command == command && holder.kind.shown == shown
    when (ControlFollowUp.tap(holder, seen, same)) {
      Tap.Issue -> issue(operation, key, command, shown, null, reply)
      Tap.Drop -> reply.complete(IntentResult.Issued(checkNotNull(holder).operation))
      Tap.Retry -> outbox.retry(checkNotNull(holder).operation, thread, subscription.currentOn).answer(reply, IntentResult::Retried)
      Tap.Replace -> issue(operation, key, command, shown, Seen(checkNotNull(seen).id, seen.attempt), reply)
    }
  }

  private fun issue(operation: OperationId, key: ControlKey, command: ControlCommand, shown: RequestShown?, replaces: Seen?, reply: CompletableDeferred<IntentResult>) {
    controls.submitted(key, operation)
    presenter?.controlSubmitted(operation, command)
    val kind = Operations.kindOf(command)
    val stored = outbox.control(operation, command, shown, subscription.currentOn, replaces)
    stored.invokeOnCompletion { failure ->
      if (failure != null) {
        post(ThreadMessage.ControlAnswered(key, operation, kind, null))
        reply.completeExceptionally(failure)
        return@invokeOnCompletion
      }
      val result = stored.getCompleted()
      post(ThreadMessage.ControlAnswered(key, operation, kind, result))
      reply.complete(
        when (result) {
          is ControlResult.Duplicate -> IntentResult.Issued(result.holder)
          ControlResult.Gone -> IntentResult.UnknownOperation
          is ControlResult.Stored -> IntentResult.Issued(operation)
        }
      )
    }
  }

  private fun retry(intent: ThreadIntent.Retry, state: ThreadState?, freshness: Freshness, reply: CompletableDeferred<IntentResult>) {
    val operation = intent.operation
    val receipt = outbox.receipts.value[operation]
    if (receipt == null || receipt.thread != thread) {
      reply.complete(IntentResult.UnknownOperation)
      return
    }
    subscription.renew()
    parts.toEngine(EngineMessage.Hurry(this))
    val kind = receipt.kind
    val refusal = if (kind is OperationKind.Control) ThreadIntents.refusal(kind.command, kind.shown, state, freshness, parts.grant) else null
    if (refusal != null) {
      reply.complete(IntentResult.Refused(refusal))
      return
    }
    val reopened = if (receipt.status is ReceiptStatus.Held && kind is OperationKind.Message) outbox.confirm(operation, thread) else outbox.retry(operation, thread, subscription.currentOn, intent.startsPaused)
    reopened.answer(reply, IntentResult::Retried)
  }

  private fun <T> Deferred<T>.answer(reply: CompletableDeferred<IntentResult>, result: (T) -> IntentResult) {
    invokeOnCompletion { failure -> if (failure == null) reply.complete(result(getCompleted())) else reply.completeExceptionally(failure) }
  }

  private fun followReceipts(receipts: Map<OperationId, Receipt>) {
    val mine = receipts.values.filter { it.thread == thread }
    if (mine != threadReceipts) {
      threadReceipts = mine
      presenter?.invalidate()
    }
    var waiting: ArrayList<String>? = null
    for (receipt in receipts.values) {
      val kind = receipt.kind
      if (receipt.thread != thread || kind !is OperationKind.Message || receipt.status == ReceiptStatus.Echoed) continue
      (waiting ?: ArrayList<String>().also { waiting = it }).add(kind.messageId)
    }
    awaitingEcho = waiting ?: emptyList()
    if (awaitingEcho.isNotEmpty()) checkEchoes()
    val before = controls.outcomes
    if (controls.receipts(receipts, subscription.completions)) subscription.refresh()
    if (!controls.isEmpty) checkControls = true
    if (controls.outcomes !== before) changed = true
  }

  private fun checkEchoes() {
    val state = subscription.state ?: return
    var left: ArrayList<String>? = null
    for (messageId in awaitingEcho) {
      if (messageId in state.messages) outbox.echoed(thread, messageId) else (left ?: ArrayList<String>().also { left = it }).add(messageId)
    }
    awaitingEcho = left ?: emptyList()
  }

  private fun loadOlder(state: ThreadState?) {
    val cursor = state?.timeline?.olderCursor ?: return
    val gen = subscription.baseGen
    if (fillCursor == cursor && fillGen == gen) return
    if (!subscription.amend(gen, state.copy(timeline = state.timeline.copy(olderLoad = LoadState.Loading)), Changes.Marked)) return
    fillCursor = cursor
    fillGen = gen
    val forms = parts.forms.requested(OptInStream.Thread)
    fetch({ failure -> ThreadMessage.FillFailed(gen, cursor, failure.message ?: "history fill failed", (failure as? WireFault)?.form) }) {
      val body = parts.fills.history(thread, cursor, forms)
      ThreadMessage.FillLoaded(gen, cursor, ThreadStreamCodec(thread).decodeHistoryPage(body), body.length)
    }
  }

  private fun awaitedFill(gen: Long, cursor: String): ThreadState? {
    val asked = fillCursor == cursor && fillGen == gen
    if (asked) fillCursor = null
    val state = subscription.state
    if (!asked || state == null || gen != subscription.baseGen || state.timeline.olderCursor != cursor) {
      report(StreamFault.StaleFill(cursor))
      return null
    }
    return state
  }

  private fun fillLoaded(reply: ThreadMessage.FillLoaded) {
    val state = awaitedFill(reply.gen, reply.cursor) ?: return
    when (val merged = ThreadReducer.mergeHistory(state, reply.page, reply.cursor)) {
      is ThreadReduction.Applied -> {
        val next = Residency.pinUnreplayable(merged.state, reply.page, reply.cursor)
        if (subscription.amend(reply.gen, next, Changes.Amended)) measured(HeapCost.stateBytes(next))
      }
      ThreadReduction.Unchanged -> fillEnded(reply.gen, state, LoadState.Idle)
      is ThreadReduction.Rejected -> {
        val reason = merged.reason
        if (reason is Rejection.StaleFill) report(StreamFault.StaleFill(reply.cursor)) else report(StreamFault.Rejected(reason.toString(), reason.form))
        fillEnded(reply.gen, state, LoadState.Failed(reason.toString()))
      }
    }
  }

  private fun fillFailed(reply: ThreadMessage.FillFailed) {
    val state = awaitedFill(reply.gen, reply.cursor) ?: return
    report(StreamFault.FillFailed(reply.reason))
    if (reply.form != null && parts.forms.fault(reply.form)) report(StreamFault.FormDisabled(reply.form))
    fillEnded(reply.gen, state, LoadState.Failed(reply.reason))
  }

  private fun fillEnded(gen: Long, state: ThreadState, load: LoadState) {
    subscription.amend(gen, state.copy(timeline = state.timeline.copy(olderLoad = load)), Changes.Marked)
  }

  private fun askAgain(listed: Seq, held: ThreadState?) {
    if (held == null || held.cursor >= listed || !subscription.isLive) return
    report(StreamFault.FellBehind(listed.value, held.cursor.value))
    subscription.refresh()
  }

  private fun trim(targetBytes: Long, held: ThreadState?) {
    var state = held ?: return
    var bytes = approxBytes
    while (bytes > targetBytes) {
      val smaller = Residency.dropFarPage(state) ?: break
      bytes = HeapCost.stateBytes(smaller)
      state = smaller
    }
    if (state !== held && subscription.amend(subscription.baseGen, state, Changes.Amended)) measured(bytes)
    if (bytes > targetBytes && Residency.holdsHistory(state)) subscription.rewindow()
  }

  private fun encoded(result: ThreadMessage.Encoded) {
    if (result.failure != null) report(StreamFault.StoreFailed(result.failure.toString()))
    if (writes.encoded(result.failure)) subscription.state?.let { measured(HeapCost.stateBytes(it)) }
  }

  private fun grew(bytes: Long) {
    approxBytes += bytes
    if (approxBytes - reportedBytes >= REPORT_GROWTH_BYTES) measured(approxBytes)
  }

  private fun measured(bytes: Long) {
    approxBytes = bytes
    reportedBytes = bytes
    parts.toEngine(EngineMessage.ModelBytes(this, bytes + presentedBytes))
  }

  private companion object {
    const val REPORT_GROWTH_BYTES = 64L * 1024
    const val HEAP_PER_WIRE_CHAR = 1L
    const val MAX_REFUSALS = 8
    val CONTROL_CHANGES = Changes.Freshness + Changes.Completed + Changes.Replaced + Changes.Restored + Changes.Amended + Changes.Terminal + Changes.Cleared
  }
}
