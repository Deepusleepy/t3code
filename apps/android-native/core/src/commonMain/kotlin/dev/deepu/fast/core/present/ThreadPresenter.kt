package dev.deepu.fast.core.present

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.Changes
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.StaleReason
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.MessageShown
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.FeedDeriver
import dev.deepu.fast.core.present.derive.RequestCards
import dev.deepu.fast.core.present.derive.msOrNull

internal class ThreadPresenter(val owner: Any = Any(), private val unpresentedPatches: Int = 2, private val inlineOpenBlockChars: Int = 4_096) {
  private var deriver = FeedDeriver()
  private val cards = RequestCards()
  val window = MarkdownWindow()
  private var rows: ChunkedList<FeedRow> = ChunkedList.empty()
  private val index = HashMap<String, Int>()
  private var last: ThreadModel? = null
  private val submitting = LinkedHashMap<OperationId, MessageShown>()
  private val submittingControls = LinkedHashMap<OperationId, ControlCommand>()
  private var proofRuns: RecordMap<Run>? = null
  private var proofCompleted: Run? = null
  private var derivedTimeline: Timeline? = null
  private val messageRows = HashMap<String, Int>()
  private val folded = HashSet<String>()
  private var toggled: Set<String> = emptySet()
  private var lastTarget: String? = null
  private var lastRow = NO_ROW
  private var dirtyRows = IntArray(4)
  private var dirtyItems = arrayOfNulls<String>(4)
  private var dirtyCount = 0
  private var unslotted = false
  private var unreported = LongArray(4)
  private var unreportedCount = 0

  /** A change the next turn must derive: set by the turn that cannot patch, cleared by the derive. */
  var needsDerive = false

  /** The thread changed while no handle held it. The next lease derives once. */
  var stale = false

  /** What the lane is asked to parse. The owner sets it. */
  var lane: (LaneParse) -> Unit = {}

  var derives = 0L
    private set

  var patches = 0L
    private set

  val parsedRows: Int
    get() = window.parsedRows

  val hasDirty: Boolean
    get() = dirtyCount > 0

  val hasCredit: Boolean
    get() = unreportedCount < unpresentedPatches

  val published: ThreadModel?
    get() = last

  /** Resolves a fast delta's target to its row before the reducer runs. No key string is built. */
  fun note(delta: ThreadStreamValue.TextDelta, items: RecordMap<TurnItem>) {
    val itemId: String
    val messageId: String
    when (delta.target) {
      DeltaTarget.Message -> {
        itemId = delta.mirrorItemId?.value ?: return unslot()
        messageId = delta.id
      }
      DeltaTarget.TurnItem -> {
        itemId = delta.id
        messageId = (items[delta.id] as? TurnItem.AssistantMessage)?.messageId?.value ?: return unslot()
      }
      DeltaTarget.Plan -> return unslot()
    }
    val row =
      if (messageId == lastTarget) lastRow
      else (messageRows[messageId] ?: if (messageId in folded) FOLDED_ROW else NO_ROW).also {
        lastTarget = messageId
        lastRow = it
      }
    when (row) {
      NO_ROW -> unslot()
      FOLDED_ROW -> Unit
      else -> {
        markDirty(row, itemId)
        window.grew(rows[row].key, delta.chunk.length)
      }
    }
  }

  /** The turn changed only text the patch can place: every value a fast delta, every target on a row, the timeline the one last derived. */
  fun isContentPatch(changes: Changes, allFast: Boolean, state: ThreadState?): Boolean =
    (changes == Changes.Content || (changes.isEmpty && !needsDerive)) && allFast && !unslotted && !stale && last != null && state != null &&
      state.timeline === derivedTimeline

  /** Whether the dirty rows can be patched on the socket reader: no long open block, no long fence closing, no whole parse of a long row. */
  fun patchesInline(state: ThreadState): Boolean {
    for (at in 0 until dirtyCount) {
      val row = rows[dirtyRows[at]]
      if (!window.isWanted(row.key)) continue
      val item = state.items[dirtyItems[at]!!] as? TurnItem.AssistantMessage ?: return false
      if (!window.patchesInline(row.key, item.text, inlineOpenBlockChars, LONG_FENCE_CHARS)) return false
    }
    return true
  }

  /** Builds each dirty row again with its new text. Null when nothing changed. A target that left the items asks for a derive instead. */
  fun patch(view: ThreadView, leased: Boolean): ThreadModel? {
    val state = view.state ?: return null.also { needsDerive = true }
    val prior = last ?: return null.also { needsDerive = true }
    var next = rows
    for (at in 0 until dirtyCount) {
      val position = dirtyRows[at]
      val row = next[position] as? AssistantMessageRow
      val item = state.items[dirtyItems[at]!!] as? TurnItem.AssistantMessage
      if (row == null || item == null) {
        clearDirty()
        needsDerive = true
        return null
      }
      if (row.text === item.text) continue
      val blocks = window.patched(row.key, item.text, leased && window.isWanted(row.key))
      next = next.set(position, AssistantMessageRow(row.key, row.foldKey, row.messageId, item.text, blocks, row.streaming))
    }
    clearDirty()
    if (next === rows) return null
    rows = next
    patches++
    val model = ThreadModel(Revisions.next(), prior.status, prior.header, next, prior.older, prior.stop, prior.requests, prior.composer, prior.operations, owner, proofOf(view))
    last = model
    if (unreportedCount == unreported.size) unreported = unreported.copyOf(unreportedCount * 2)
    unreported[unreportedCount++] = model.revision
    return model
  }

  /** A frame showing [revision] was drawn: every patch up to it is reported. */
  fun presented(revision: Long) {
    var kept = 0
    for (at in 0 until unreportedCount) if (unreported[at] > revision) unreported[kept++] = unreported[at]
    unreportedCount = kept
  }

  fun resetCredit() {
    unreportedCount = 0
  }

  fun folds(next: Set<String>): Boolean {
    if (next == toggled) return false
    toggled = next
    needsDerive = true
    return true
  }

  fun viewport(first: String, last: String): Boolean = window.viewport(first, last, index)

  /** Attaches and evicts parses for the current wanted rows. Null when no row changed. */
  fun applyWindow(view: ThreadView): ThreadModel? {
    val next = window.apply(rows, index, lane)
    return republish(next, view)
  }

  fun parsed(key: String, source: TextChunks, doc: StreamingMarkdown?, view: ThreadView): ThreadModel? {
    val next = window.parsed(key, source, doc, rows, index)
    val model = republish(next, view)
    if (!window.lanePending()) return applyWindow(view) ?: model
    return model
  }

  /** The thread is retained with no lease: drop the derive caches, keep the last model and the parses that fit the retained cap. */
  fun retain() {
    deriver = FeedDeriver()
    rows = window.retain(rows, index)
    stale = true
    clearDirty()
  }

  /** A lease came: the window gets its foreground caps back. */
  fun leased() {
    window.caps = WindowCaps.Foreground
    resetCredit()
  }

  private fun republish(next: ChunkedList<FeedRow>, view: ThreadView): ThreadModel? {
    val prior = last ?: return null
    if (next === rows) return null
    rows = next
    val model = ThreadModel(Revisions.next(), prior.status, prior.header, next, prior.older, prior.stop, prior.requests, prior.composer, prior.operations, owner, proofOf(view))
    last = model
    return model
  }

  private fun unslot() {
    unslotted = true
  }

  private fun markDirty(row: Int, itemId: String) {
    for (at in 0 until dirtyCount) {
      if (dirtyRows[at] == row) {
        dirtyItems[at] = itemId
        return
      }
    }
    if (dirtyCount == dirtyRows.size) {
      dirtyRows = dirtyRows.copyOf(dirtyCount * 2)
      dirtyItems = dirtyItems.copyOf(dirtyCount * 2)
    }
    dirtyRows[dirtyCount] = row
    dirtyItems[dirtyCount] = itemId
    dirtyCount++
  }

  private fun clearDirty() {
    for (at in 0 until dirtyCount) dirtyItems[at] = null
    dirtyCount = 0
    unslotted = false
  }

  /** The structural derive. Publishes at once, whatever the credit. */
  fun present(view: ThreadView, receipts: Collection<Receipt>, project: String?, refusals: List<OperationModel>): ThreadModel {
    derives++
    needsDerive = false
    stale = false
    clearDirty()
    lastTarget = null
    val state = view.state
    val status = status(view.freshness, state)
    val shows = state != null && status != ThreadStatus.Forbidden && status != ThreadStatus.Deleted
    derivedTimeline = if (shows) state!!.timeline else null
    val blocked = status == ThreadStatus.Forbidden || status == ThreadStatus.Deleted
    val pending = if (blocked) NO_PENDING else pending(state, receipts)
    val timeline = if (shows) visible(deriver.derive(state!!)) else emptyList()
    place(if (pending.rows.isEmpty()) timeline else timeline + pending.rows)
    window.rebuilt()
    rows = window.apply(rows, index, lane)
    val outcomes = view.controls
    val controls = controls(receipts, outcomes)
    val current = status == ThreadStatus.Current
    val requests = if (shows) cards.derive(state!!, current) { controls.byRequest[it.value] } else emptyList()
    val stop = if (shows) stop(state!!, controls.byRun) else null
    val homed = HashSet<OperationId>()
    for (card in requests) card.operation?.let { homed.add(it.id) }
    stop?.operation?.let { homed.add(it.id) }
    val operations = ArrayList<OperationModel>(refusals)
    operations.addAll(pending.others)
    for (operation in controls.all) if (operation.id !in homed && operation.id !in controls.settled) operations.add(operation)
    val model =
      ThreadModel(
        revision = 0,
        status = status,
        header = header(state, project),
        rows = rows,
        older = if (shows) older(state) else OlderHistory.None,
        stop = stop,
        requests = requests,
        composer = composer(status, state),
        operations = operations,
        owner = owner,
        proof = proofOf(view),
      )
    val prior = last
    if (prior != null && same(prior, model)) return prior
    val published =
      ThreadModel(Revisions.next(), model.status, model.header, model.rows, model.older, model.stop, model.requests, model.composer, model.operations, owner, model.proof)
    last = published
    return published
  }

  /** A send the owner is storing now: its row shows from this turn until its receipt replaces it. */
  fun submitting(operation: OperationId, shown: MessageShown) {
    submitting[operation] = shown
    needsDerive = true
  }

  /** The send stored nothing, or its receipt now stands for it. */
  fun submitted(operation: OperationId) {
    if (submitting.remove(operation) != null) needsDerive = true
  }

  fun controlSubmitted(operation: OperationId, command: ControlCommand) {
    submittingControls[operation] = command
    needsDerive = true
  }

  fun controlAnswered(operation: OperationId) {
    if (submittingControls.remove(operation) != null) needsDerive = true
  }

  private class Pending(val rows: List<FeedRow>, val others: List<OperationModel>)

  private class Held(val operation: OperationModel, val shown: MessageShown)

  /** One row per message id that the thread does not show yet, oldest first; later operations with the same id are discard-only items. */
  private fun pending(state: ThreadState?, receipts: Collection<Receipt>): Pending {
    var held: ArrayList<Held>? = null
    for (receipt in receipts) {
      val kind = receipt.kind as? OperationKind.Message ?: continue
      submitting.remove(receipt.id)
      val operation = Operations.describe(receipt, null) ?: continue
      (held ?: ArrayList<Held>().also { held = it }).add(Held(operation, kind.shown))
    }
    for ((id, shown) in submitting) (held ?: ArrayList<Held>().also { held = it }).add(Held(Operations.submitting(id), shown))
    val all = held ?: return NO_PENDING
    all.sortBy { it.shown.createdAtMs }
    val rows = ArrayList<FeedRow>(all.size)
    var others: ArrayList<OperationModel>? = null
    val seen = HashSet<String>()
    for (entry in all) {
      val id = entry.shown.messageId.value
      if (state != null && state.messages[id] != null) continue
      if (!seen.add(id)) {
        (others ?: ArrayList<OperationModel>().also { others = it }).add(entry.operation.copy(canRetry = false, canDiscard = true))
        continue
      }
      val shown = entry.shown
      val pending = Delivery.Pending(entry.operation, shown.target, label(state, shown.target))
      rows.add(UserMessageRow("user:$id", null, shown.messageId, shown.text, shown.attachments, shown.createdAtMs, pending))
    }
    return Pending(rows, others ?: emptyList())
  }

  private fun label(state: ThreadState?, target: SendTarget): String? {
    val run =
      when (target) {
        is SendTarget.Steer -> target.run
        is SendTarget.Restart -> target.run
        SendTarget.Auto, SendTarget.Queue -> return null
      }
    val started = state?.runs?.get(run.value) ?: return null
    val text = state.messages[started.userMessageId.value]?.text?.toString() ?: return null
    val line = text.trim().substringBefore('\n').trim()
    return if (line.length <= LABEL_CHARS) line else line.substring(0, LABEL_CHARS).trimEnd()
  }

  private fun proofOf(view: ThreadView): VisitProof? {
    val state = view.state ?: return null
    return if (view.freshness == Freshness.Current && view.source == ViewSource.Live) proof(view.currentOn, state) else null
  }

  private fun same(a: ThreadModel, b: ThreadModel): Boolean =
    a.status == b.status && a.header == b.header && a.rows === b.rows && a.older == b.older && a.stop == b.stop && a.requests === b.requests &&
      a.composer == b.composer && a.operations == b.operations && sameProof(a.proof, b.proof)

  private fun sameProof(a: VisitProof?, b: VisitProof?): Boolean =
    a === b || (a != null && b != null && a.session == b.session && a.activityAt == b.activityAt && a.completedRun == b.completedRun && a.completedAt == b.completedAt)

  /** Drops the members of every collapsed fold. A fold is open by default while it works or waits; a toggle flips that. */
  private fun visible(derived: List<FeedRow>): List<FeedRow> {
    folded.clear()
    var hidden: HashSet<String>? = null
    for (row in derived) {
      if (row !is RunFoldRow) continue
      val open = (row.kind == FoldKind.Working || row.kind == FoldKind.Pending) != (row.key in toggled)
      if (!open) (hidden ?: HashSet<String>().also { hidden = it }).add(row.key)
    }
    val closed = hidden ?: return derived
    val out = ArrayList<FeedRow>(derived.size)
    for (row in derived) {
      val fold = row.foldKey
      if (fold != null && fold in closed) {
        if (row is AssistantMessageRow) folded.add(row.messageId.value)
      } else {
        out.add(row)
      }
    }
    return out
  }

  private fun place(next: List<FeedRow>) {
    val current = rows
    val shared = minOf(current.size, next.size)
    var first = 0
    while (first < shared && sameButBlocks(current[first], next[first])) first++
    if (first == current.size && first == next.size) return
    var tail: ArrayList<FeedRow>? = null
    for (at in first until next.size) {
      val row = next[at]
      val held = index[row.key]?.let { if (it < current.size) current[it] else null }
      if (held != null && held !== row && sameButBlocks(held, row)) {
        val out = tail ?: ArrayList<FeedRow>(next.size - first).also { list -> for (copied in first until at) list.add(next[copied]) }
        tail = out
        out.add(held)
      } else {
        tail?.add(row)
      }
    }
    for (at in first until current.size) {
      val key = current[at].key
      if ((index[key] ?: -1) >= first) index.remove(key)
      val row = current[at]
      if (row is AssistantMessageRow && (messageRows[row.messageId.value] ?: -1) >= first) messageRows.remove(row.messageId.value)
    }
    val placed = tail ?: next.subList(first, next.size)
    for (at in placed.indices) {
      val row = placed[at]
      index[row.key] = first + at
      if (row is AssistantMessageRow) messageRows[row.messageId.value] = first + at
    }
    rows = current.withTail(first, placed)
  }

  private class Controls(val all: List<OperationModel>, val byRequest: Map<String, OperationModel>, val byRun: Map<String, OperationModel>, val settled: Set<OperationId>)

  private fun controls(receipts: Collection<Receipt>, outcomes: Map<OperationId, ControlOutcome>): Controls {
    if (receipts.isEmpty() && submittingControls.isEmpty()) return NO_CONTROLS
    val all = ArrayList<OperationModel>()
    val byRequest = HashMap<String, OperationModel>()
    val byRun = HashMap<String, OperationModel>()
    var settled: HashSet<OperationId>? = null
    fun place(model: OperationModel, command: ControlCommand?) {
      all.add(model)
      when (command) {
        is ControlCommand.Stop -> byRun[command.run.value] = model
        is ControlCommand.Respond -> byRequest[command.request.value] = model
        is ControlCommand.Answer -> byRequest[command.request.value] = model
        is ControlCommand.Dismiss -> byRequest[command.request.value] = model
        null -> {}
      }
    }
    for (receipt in receipts) {
      val kind = receipt.kind
      if (kind is OperationKind.Message) continue
      submittingControls.remove(receipt.id)
      val model = Operations.describe(receipt, outcomes[receipt.id]) ?: continue
      if (receipt.status == ReceiptStatus.Accepted) (settled ?: HashSet<OperationId>().also { settled = it }).add(model.id)
      place(model, (kind as? OperationKind.Control)?.command)
    }
    for ((id, command) in submittingControls) place(Operations.submitting(id, Operations.kindOf(command)), command)
    return Controls(all, byRequest, byRun, settled ?: emptySet())
  }

  private fun stop(state: ThreadState, byRun: Map<String, OperationModel>): StopControl? {
    var executing: Run? = null
    state.runs.forEach { run -> if (run.status.isExecuting && (executing == null || run.ordinal > executing!!.ordinal)) executing = run }
    val run = executing ?: return null
    return StopControl(run.id, run.startedAt.msOrNull(), byRun[run.id.value])
  }

  private fun header(state: ThreadState?, project: String?): ThreadHeader {
    val meta = state?.meta ?: return ThreadHeader("", project, null, null)
    return ThreadHeader(meta.title, project, meta.providerInstanceId.ifEmpty { null }, meta.model.ifEmpty { null })
  }

  private fun older(state: ThreadState?): OlderHistory {
    val timeline = state?.timeline ?: return OlderHistory.None
    if (timeline.olderCursor == null) return OlderHistory.None
    return when (timeline.olderLoad) {
      LoadState.Idle -> OlderHistory.Available
      LoadState.Loading -> OlderHistory.Loading
      is LoadState.Failed -> OlderHistory.Failed
    }
  }

  private fun composer(status: ThreadStatus, state: ThreadState?): ComposerModel {
    val offer =
      when {
        status == ThreadStatus.Deleted || status == ThreadStatus.Forbidden || status == ThreadStatus.Failed || status == ThreadStatus.Unpaired -> SendOffer.Unavailable
        state != null && state.runs.any { it.status.isActive } -> SendOffer.Queue
        else -> SendOffer.Send
      }
    return if (offer == SendOffer.Send) SEND else if (offer == SendOffer.Queue) QUEUE else UNAVAILABLE
  }

  private fun proof(session: Long, state: ThreadState): VisitProof {
    if (state.runs !== proofRuns) {
      var completed: Run? = null
      state.runs.forEach { run -> if (run.status.isTerminal && (completed == null || run.ordinal > completed!!.ordinal)) completed = run }
      proofRuns = state.runs
      proofCompleted = completed
    }
    val run = proofCompleted
    val held = last?.proof
    if (held != null && held.session == session && held.activityAt == state.activityAt && held.completedRun == run?.id && held.completedAt == (run?.completedAt ?: dev.deepu.fast.core.domain.Timestamp.None)) return held
    return VisitProof(session, state.activityAt, run?.id, run?.completedAt ?: dev.deepu.fast.core.domain.Timestamp.None)
  }

  companion object {
    const val DEFAULT_WINDOW_ROWS = MarkdownWindow.DEFAULT_ROWS
    const val LONG_FENCE_CHARS = 1_024
    private const val NO_ROW = -1
    private const val LABEL_CHARS = 60
    private val NO_PENDING = Pending(emptyList(), emptyList())
    private const val FOLDED_ROW = -2

    /** Same row apart from its parse: the held row keeps the blocks the window attached. */
    fun sameButBlocks(held: FeedRow, row: FeedRow): Boolean =
      held === row ||
        when (held) {
          is AssistantMessageRow -> row is AssistantMessageRow && held.key == row.key && held.foldKey == row.foldKey && held.messageId == row.messageId && held.text === row.text && held.streaming == row.streaming && row.blocks == null
          is PlanRow -> row is PlanRow && held.key == row.key && held.foldKey == row.foldKey && held.itemId == row.itemId && held.text === row.text && held.streaming == row.streaming && row.blocks == null
          is UserMessageRow -> held.delivery is Delivery.Pending && row is UserMessageRow && samePending(held, row)
          else -> false
        }
    private fun samePending(held: UserMessageRow, row: UserMessageRow): Boolean =
      held.key == row.key && held.foldKey == row.foldKey && held.messageId == row.messageId && held.text == row.text && held.attachments == row.attachments &&
        held.sentAtEpochMs == row.sentAtEpochMs && held.delivery == row.delivery

    private val NO_CONTROLS = Controls(emptyList(), emptyMap(), emptyMap(), emptySet())
    private val SEND = ComposerModel(SendOffer.Send)
    private val QUEUE = ComposerModel(SendOffer.Queue)
    private val UNAVAILABLE = ComposerModel(SendOffer.Unavailable)

    /** The model a thread shows before its first derive. */
    /** The last model of a thread whose engine stopped: what it showed, and nothing to act on. */
    fun ended(prior: ThreadModel): ThreadModel =
      ThreadModel(Revisions.next(), ThreadStatus.Unpaired, prior.header, prior.rows, OlderHistory.None, null, emptyList(), UNAVAILABLE, emptyList(), prior.owner, null)

    /** The one model of a handle that never had a thread behind it. */
    fun unbound(status: ThreadStatus): ThreadModel =
      ThreadModel(Revisions.next(), status, ThreadHeader("", null, null, null), emptyList(), OlderHistory.None, null, emptyList(), UNAVAILABLE, emptyList(), Any(), null)

    fun opening(owner: Any): ThreadModel =
      ThreadModel(0, ThreadStatus.Opening, ThreadHeader("", null, null, null), emptyList(), OlderHistory.None, null, emptyList(), SEND, emptyList(), owner, null)

    fun status(freshness: Freshness, state: ThreadState?): ThreadStatus =
      when (freshness) {
        Freshness.Current -> ThreadStatus.Current
        Freshness.Syncing -> if (state == null) ThreadStatus.Opening else ThreadStatus.Syncing
        Freshness.Deleted -> ThreadStatus.Deleted
        Freshness.Forbidden -> ThreadStatus.Forbidden
        is Freshness.Failed -> ThreadStatus.Failed
        is Freshness.Stale ->
          when (freshness.reason) {
            StaleReason.Paused -> ThreadStatus.Paused
            StaleReason.Offline -> ThreadStatus.Offline
            StaleReason.Retrying -> ThreadStatus.Retrying
            StaleReason.Diverged -> ThreadStatus.Recovering
          }
      }
  }
}
