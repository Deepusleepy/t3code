package dev.deepu.fast.core.present

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.StaleReason
import dev.deepu.fast.core.engine.ThreadView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.markdown.StreamingMarkdown
import dev.deepu.fast.core.markdown.StreamingParser
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.derive.FeedDeriver
import dev.deepu.fast.core.present.derive.RequestCards
import dev.deepu.fast.core.present.derive.SameRow
import dev.deepu.fast.core.present.derive.msOrNull

internal class ThreadPresenter(val owner: Any = Any()) {
  private sealed interface Parse {
    val source: TextChunks

    class Parsed(val doc: StreamingMarkdown) : Parse {
      override val source: TextChunks
        get() = doc.source
    }

    class Plain(override val source: TextChunks) : Parse
  }

  private val deriver = FeedDeriver()
  private val cards = RequestCards()
  private val parses = HashMap<String, Parse>()
  private var rows: ChunkedList<FeedRow> = ChunkedList.empty()
  private val index = HashMap<String, Int>()
  private var last: ThreadModel? = null

  val parsedRows: Int
    get() = parses.values.count { it is Parse.Parsed }

  fun present(view: ThreadView, receipts: Collection<Receipt>, project: String?, refusals: List<OperationModel>): ThreadModel {
    val state = view.state
    val status = status(view.freshness, state)
    val shows = state != null && status != ThreadStatus.Forbidden
    place(if (shows) window(deriver.derive(state!!)) else emptyList())
    val outcomes = view.controls
    val controls = controls(receipts, outcomes)
    val current = status == ThreadStatus.Current
    val requests = if (shows) cards.derive(state!!, current) { controls.byRequest[it.value] } else emptyList()
    val stop = if (shows) stop(state!!, controls.byRun) else null
    val homed = HashSet<OperationId>()
    for (card in requests) card.operation?.let { homed.add(it.id) }
    stop?.operation?.let { homed.add(it.id) }
    val operations = ArrayList<OperationModel>(refusals)
    for (operation in controls.all) if (operation.id !in homed) operations.add(operation)
    val model =
      ThreadModel(
        revision = 0,
        status = status,
        header = header(state, project),
        rows = rows,
        older = older(state),
        stop = stop,
        requests = requests,
        composer = composer(status, state),
        operations = operations,
        owner = owner,
        proof = if (state != null && view.freshness == Freshness.Current && view.source == ViewSource.Live) proof(view.currentOn, state) else null,
      )
    val prior = last
    if (prior != null && same(prior, model)) return prior
    val published =
      ThreadModel(Revisions.next(), model.status, model.header, model.rows, model.older, model.stop, model.requests, model.composer, model.operations, owner, model.proof)
    last = published
    return published
  }

  private fun same(a: ThreadModel, b: ThreadModel): Boolean =
    a.status == b.status && a.header == b.header && a.rows === b.rows && a.older == b.older && a.stop == b.stop && a.requests === b.requests &&
      a.composer == b.composer && a.operations == b.operations && sameProof(a.proof, b.proof)

  private fun sameProof(a: VisitProof?, b: VisitProof?): Boolean =
    a === b || (a != null && b != null && a.session == b.session && a.activityAt == b.activityAt && a.completedRun == b.completedRun && a.completedAt == b.completedAt)

  private fun window(derived: List<FeedRow>): List<FeedRow> {
    val from = maxOf(0, derived.size - DEFAULT_WINDOW_ROWS)
    val wanted = HashSet<String>()
    var out: ArrayList<FeedRow>? = null
    for (i in from until derived.size) {
      val row = derived[i]
      val text =
        when (row) {
          is AssistantMessageRow -> row.text
          is PlanRow -> row.text
          else -> continue
        }
      wanted.add(row.key)
      val blocks = blocksFor(row.key, text) ?: continue
      val attached = withBlocks(row, blocks)
      val prior = index[row.key]?.let { rows[it] }
      val chosen = if (prior != null && SameRow.same(prior, attached)) prior else attached
      (out ?: ArrayList(derived).also { out = it })[i] = chosen
    }
    if (parses.size > wanted.size) parses.keys.retainAll(wanted)
    return out ?: derived
  }

  private fun blocksFor(key: String, text: TextChunks): List<dev.deepu.fast.core.model.MdBlock>? {
    val held = parses[key]
    if (held != null && held.source === text) return (held as? Parse.Parsed)?.doc?.blocks
    val doc = StreamingParser.parse(text)
    parses[key] = if (doc == null) Parse.Plain(text) else Parse.Parsed(doc)
    return doc?.blocks
  }

  private fun withBlocks(row: FeedRow, blocks: List<dev.deepu.fast.core.model.MdBlock>): FeedRow =
    when (row) {
      is AssistantMessageRow -> if (row.blocks === blocks) row else AssistantMessageRow(row.key, row.foldKey, row.messageId, row.text, blocks, row.streaming)
      is PlanRow -> if (row.blocks === blocks) row else PlanRow(row.key, row.foldKey, row.itemId, row.text, blocks, row.streaming)
      else -> row
    }

  private fun place(next: List<FeedRow>) {
    val current = rows
    val shared = minOf(current.size, next.size)
    var first = 0
    while (first < shared && current[first] === next[first]) first++
    if (first == current.size && first == next.size) return
    for (i in first until current.size) {
      val key = current[i].key
      if ((index[key] ?: -1) >= first) index.remove(key)
    }
    for (i in first until next.size) index[next[i].key] = i
    rows = current.withTail(first, next.subList(first, next.size))
  }

  private class Controls(val all: List<OperationModel>, val byRequest: Map<String, OperationModel>, val byRun: Map<String, OperationModel>)

  private fun controls(receipts: Collection<Receipt>, outcomes: Map<OperationId, ControlOutcome>): Controls {
    if (receipts.isEmpty()) return NO_CONTROLS
    val all = ArrayList<OperationModel>()
    val byRequest = HashMap<String, OperationModel>()
    val byRun = HashMap<String, OperationModel>()
    for (receipt in receipts) {
      val kind = receipt.kind
      if (kind is OperationKind.Message) continue
      val model = Operations.describe(receipt, outcomes[receipt.id]) ?: continue
      all.add(model)
      when (val command = (kind as? OperationKind.Control)?.command) {
        is ControlCommand.Stop -> byRun[command.run.value] = model
        is ControlCommand.Respond -> byRequest[command.request.value] = model
        is ControlCommand.Answer -> byRequest[command.request.value] = model
        is ControlCommand.Dismiss -> byRequest[command.request.value] = model
        null -> {}
      }
    }
    return Controls(all, byRequest, byRun)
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
    var completed: Run? = null
    state.runs.forEach { run -> if (run.status.isTerminal && (completed == null || run.ordinal > completed!!.ordinal)) completed = run }
    val run = completed
    return VisitProof(session, state.activityAt, run?.id, run?.completedAt ?: dev.deepu.fast.core.domain.Timestamp.None)
  }

  companion object {
    const val DEFAULT_WINDOW_ROWS = 16
    private val NO_CONTROLS = Controls(emptyList(), emptyMap(), emptyMap())
    private val SEND = ComposerModel(SendOffer.Send)
    private val QUEUE = ComposerModel(SendOffer.Queue)
    private val UNAVAILABLE = ComposerModel(SendOffer.Unavailable)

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
