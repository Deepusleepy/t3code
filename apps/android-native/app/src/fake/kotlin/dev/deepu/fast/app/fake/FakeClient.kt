package dev.deepu.fast.app.fake

import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.EnvironmentSummary
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.Startup
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.PairFailure
import dev.deepu.fast.core.PairResult
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.ThreadSession
import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.ComposerState
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.RunControl
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadHeader
import dev.deepu.fast.core.model.ThreadListState
import dev.deepu.fast.core.model.ThreadScreenState
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class FakeClient : FastClient {
  override val startup: StateFlow<Startup> = MutableStateFlow(Startup.Ready)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val transcripts = ConcurrentHashMap<String, Deferred<List<FeedRow>>>()

  override val environments: StateFlow<List<EnvironmentSummary>> =
    MutableStateFlow(
      listOf(
        EnvironmentSummary(FakeData.environment, "Studio Mac", "http://192.168.1.20:3773", ConnectionStatus.Connected),
        EnvironmentSummary(FakeData.secondEnvironment, "Build box", "http://192.168.1.31:3773", ConnectionStatus.Offline),
      )
    )

  private val list = MutableStateFlow(FakeData.threadList(System.currentTimeMillis()))
  override val threadList: StateFlow<ThreadListState> = list

  override suspend fun pair(input: String): PairResult {
    delay(400)
    val trimmed = input.trim()
    if (!trimmed.startsWith("http")) {
      return PairResult.Failed(PairFailure.InvalidLink, "That doesn't look like a pairing link.")
    }
    return PairResult.Paired(environments.value.first())
  }

  override fun prefetch(ref: ThreadRef) {
    transcriptFor(ref.threadId.value)
  }

  private fun transcriptFor(threadId: String): Deferred<List<FeedRow>> =
    transcripts.computeIfAbsent(threadId) { id ->
      scope.async {
        val now = System.currentTimeMillis()
        if (id == FakeData.BIG_THREAD) FakeData.transcript(id, FakeData.BIG_ROW_COUNT, now)
        else FakeData.shortTranscript(id, now)
      }
    }

  override fun openThread(ref: ThreadRef): ThreadSession {
    val row = list.value.rows.firstOrNull { it.ref == ref }
    val header =
      ThreadHeader(
        title = row?.title ?: "Thread",
        subtitle = row?.let { listOfNotNull(it.projectTitle, environments.value.firstOrNull()?.label).joinToString(" · ") },
        status = row?.status ?: RowStatus.Idle,
      )
    return FakeSession(ref, header, transcriptFor(ref.threadId.value), scope)
  }

  override suspend fun webUrl(environmentId: EnvironmentId, path: String): String =
    "data:text/html;charset=utf-8," +
      URLEncoder.encode(
        "<html><body style='font-family:sans-serif;padding:24px'><h2>Web view (fake client)</h2><p>Path: $path</p></body></html>",
        "UTF-8",
      ).replace("+", "%20")
}

private class FakeSession(
  override val ref: ThreadRef,
  header: ThreadHeader,
  transcript: Deferred<List<FeedRow>>,
  parent: CoroutineScope,
) : ThreadSession {
  private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob())
  private val mutable =
    MutableStateFlow(
      ThreadScreenState.empty(ref)
        .copy(
          header = header,
          composer = ComposerState(RunControl.Idle, "GPT-5 Codex", canSend = true),
          pending = FakeData.pendingFor(ref.threadId.value),
          history = HistoryState.Complete,
          sync = SyncState.Live,
        )
    )
  override val state: StateFlow<ThreadScreenState> = mutable
  private var stream: Job? = null
  private var turn = 0

  private var all: List<FeedRow> = emptyList()
  private var loadedFrom = 0

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun completedRows(transcript: Deferred<List<FeedRow>>) = transcript.getCompleted()

  init {
    if (transcript.isCompleted) {
      showTail(completedRows(transcript))
    } else {
      scope.launch { showTail(transcript.await()) }
    }
  }

  private fun showTail(rows: List<FeedRow>) {
    all = rows
    loadedFrom = turnStartAtOrBefore(rows.size - FIRST_PAGE_ROWS)
    mutable.update {
      it.copy(rows = rows.subList(loadedFrom, rows.size) + it.rows, history = if (loadedFrom > 0) HistoryState.HasOlder else HistoryState.Complete)
    }
  }

  private fun turnStartAtOrBefore(index: Int): Int {
    var i = index.coerceIn(0, all.size)
    while (i > 0 && all.getOrNull(i) !is UserMessageRow) i--
    return i
  }

  override fun loadOlder() {
    if (mutable.value.history != HistoryState.HasOlder) return
    mutable.update { it.copy(history = HistoryState.LoadingOlder) }
    scope.launch {
      delay(OLDER_PAGE_DELAY_MS)
      val from = turnStartAtOrBefore(loadedFrom - OLDER_PAGE_ROWS)
      val page = all.subList(from, loadedFrom)
      loadedFrom = from
      mutable.update { it.copy(rows = page + it.rows, history = if (from > 0) HistoryState.HasOlder else HistoryState.Complete) }
    }
  }

  override fun send(text: String) {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return
    stream?.cancel()
    turn++
    val now = System.currentTimeMillis()
    val runId = RunId("live-run-$turn")
    val foldKey = "live-fold-$turn"
    val user =
      UserMessageRow("live-user-$turn", null, 1, MessageId("live-m-$turn"), trimmed, emptyList(), now, Delivery.Sent)
    val fold = RunFoldRow(foldKey, null, 1, runId, FoldKind.Working, now, null, 0, 0)
    mutable.update {
      it.copy(
        rows = it.rows + user + fold,
        composer = it.composer.copy(run = RunControl.Running(runId, now)),
        header = it.header.copy(status = RowStatus.Working),
      )
    }
    stream = scope.launch { streamReply(foldKey, fold, now) }
  }

  private suspend fun streamReply(foldKey: String, initialFold: RunFoldRow, startedAt: Long) {
    val workKey = "live-work-$turn"
    val assistantKey = "live-assistant-$turn"
    val entry = WorkEntry(ItemId("live-w-$turn"), WorkKind.Command, "Running pnpm run test --filter sync", null, true, false, null)
    var revision = 1L
    appendRows(listOf(WorkGroupRow(workKey, foldKey, revision, "Running pnpm", true, false, listOf(entry))))
    delay(TOOL_RUN_MS)
    val done = entry.copy(label = "Ran pnpm run test --filter sync", live = false, exitCode = 0)
    replaceRow(workKey) { WorkGroupRow(workKey, foldKey, ++revision, "Ran pnpm", false, false, listOf(done)) }
    val full = FakeData.streamingReply()
    val boundaries = segmentEnds(full)
    val completed = ArrayList<MdBlock>()
    var nextBoundary = 0
    var segmentStart = 0
    val totalMs = 10_000L
    val tickMs = 33L
    val steps = (totalMs / tickMs).toInt()
    appendRows(listOf(AssistantMessageRow(assistantKey, null, ++revision, MessageId("live-a-$turn"), emptyList(), true)))
    for (step in 1..steps) {
      delay(tickMs)
      val position = (full.length.toLong() * step / steps).toInt()
      while (nextBoundary < boundaries.size && boundaries[nextBoundary] <= position) {
        completed += FakeMarkdown.parse(full.substring(segmentStart, boundaries[nextBoundary]))
        segmentStart = boundaries[nextBoundary]
        nextBoundary++
      }
      val tail = if (position > segmentStart) FakeMarkdown.parse(full.substring(segmentStart, position)) else emptyList()
      val blocks = ArrayList<MdBlock>(completed.size + tail.size).apply {
        addAll(completed)
        addAll(tail)
      }
      val last = step == steps
      replaceRow(assistantKey) { AssistantMessageRow(assistantKey, null, ++revision, MessageId("live-a-$turn"), blocks, !last) }
    }
    finishTurn(foldKey, initialFold.copy(kind = FoldKind.Worked, endedAtEpochMs = System.currentTimeMillis(), hiddenRowCount = 1, revision = 2))
  }

  private fun segmentEnds(text: String): IntArray {
    val ends = ArrayList<Int>()
    var inFence = false
    var i = 0
    while (i < text.length) {
      if (text.startsWith("```", i) && (i == 0 || text[i - 1] == '\n')) inFence = !inFence
      if (!inFence && text.startsWith("\n\n", i)) ends += i + 2
      i++
    }
    return ends.toIntArray()
  }

  private fun appendRows(rows: List<FeedRow>) {
    mutable.update { it.copy(rows = it.rows + rows) }
  }

  private inline fun replaceRow(key: String, crossinline next: () -> FeedRow) {
    mutable.update { state ->
      val index = state.rows.indexOfLast { it.key == key }
      if (index < 0) state
      else {
        val rows = ArrayList(state.rows)
        rows[index] = next()
        state.copy(rows = rows)
      }
    }
  }

  private fun finishTurn(foldKey: String, fold: RunFoldRow) {
    mutable.update { state ->
      val rows = ArrayList(state.rows)
      val index = rows.indexOfLast { it.key == foldKey }
      if (index >= 0) rows[index] = fold
      for (i in rows.indices) {
        val row = rows[i]
        if (row is AssistantMessageRow && row.streaming) rows[i] = row.copy(streaming = false, revision = row.revision + 1)
      }
      state.copy(rows = rows, composer = state.composer.copy(run = RunControl.Idle), header = state.header.copy(status = RowStatus.Idle))
    }
  }

  override fun stop(runId: RunId) {
    if (runId != RunId("live-run-$turn")) return
    val current = stream ?: return
    current.cancel()
    stream = null
    val foldKey = "live-fold-$turn"
    val fold = mutable.value.rows.lastOrNull { it.key == foldKey } as? RunFoldRow ?: return
    finishTurn(foldKey, fold.copy(kind = FoldKind.Stopped, endedAtEpochMs = System.currentTimeMillis(), revision = fold.revision + 1))
  }

  override fun respond(requestId: RuntimeRequestId, decision: ApprovalDecision, feedback: String?) {
    removePending(requestId)
  }

  override fun answer(requestId: RuntimeRequestId, answers: Map<String, Answer>) {
    removePending(requestId)
  }

  override fun retry(messageId: MessageId) {
    mutable.update { state ->
      state.copy(rows = state.rows.map { if (it is UserMessageRow && it.messageId == messageId) it.copy(delivery = Delivery.Sent, revision = it.revision + 1) else it })
    }
  }

  override fun discard(messageId: MessageId) {
    mutable.update { state -> state.copy(rows = state.rows.filterNot { it is UserMessageRow && it.messageId == messageId }) }
  }

  override fun dismissQuestion(requestId: RuntimeRequestId) {
    removePending(requestId)
  }

  private fun removePending(requestId: RuntimeRequestId) {
    mutable.update { state ->
      state.copy(pending = state.pending.filterNot { it.requestId == requestId }, header = state.header.copy(status = RowStatus.Idle))
    }
  }

  override fun close() {
    scope.coroutineContext[Job]?.cancel()
  }
}

private const val TOOL_RUN_MS = 3_000L
private const val FIRST_PAGE_ROWS = 200
private const val OLDER_PAGE_ROWS = 300
private const val OLDER_PAGE_DELAY_MS = 300L
