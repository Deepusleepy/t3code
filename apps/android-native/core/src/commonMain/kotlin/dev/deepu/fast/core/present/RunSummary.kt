package dev.deepu.fast.core.present

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.ThreadMeta
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.derive.WORKSPACE_PREPARATION_FAILURE_CODE
import dev.deepu.fast.core.present.derive.WORKSPACE_PREPARATION_INPUT
import dev.deepu.fast.core.present.derive.msOrNull

/** What [runs] say together, worked out once. What also depends on the thread's items is worked out once for each version of them. */
internal class RunSummary(val runs: RecordMap<Run>) {
  /** The latest run at work now. */
  var executing: Run? = null
    private set

  var hasActive = false
    private set

  /** The latest run that ended. */
  var completed: Run? = null
    private set

  /** The queue in the order it runs. */
  val queued: List<Run>

  /** Queued runs the host holds back until the user resumes them. */
  val paused: Set<RunId>

  var ran: Run? = null
    private set
  private var lastSent = Timestamp.None
  private val stopped = HashMap<RunId, Run>()

  private var setupItems: RecordMap<TurnItem>? = null
  private var setupEnded: Run? = null
  private var setupItemById: HashMap<String, Run>? = null
  private var interruptItems: RecordMap<TurnItem>? = null
  private var interruptItemById: LinkedHashMap<String, TurnItem.RunInterruptRequest>? = null
  private var activeWorkById: LinkedHashMap<String, RunningWork>? = null
  var interruptUnresponsive = false
    private set
  var interruptRequested = false
    private set
  var runWork: List<RunningWork> = emptyList()
    private set

  init {
    val waiting = ArrayList<Run>()
    runs.forEach { run ->
      if (!run.neverStarted) {
        if (run.ranAfter(ran)) ran = run
        if (run.requestedAt > lastSent) lastSent = run.requestedAt
      }
      if (run.status == RunStatus.Failed || (run.status == RunStatus.Interrupted && run.preparesWorktree && !run.startedAt.isPresent)) stopped[run.id] = run
      if (run.status == RunStatus.Queued) waiting.add(run)
      if (run.status.isActive) {
        hasActive = true
        if (run.status.isExecuting && run.ordinal > (executing?.ordinal ?: Long.MIN_VALUE)) executing = run
      } else if (run.status.isTerminal && run.ordinal > (completed?.ordinal ?: Long.MIN_VALUE)) {
        completed = run
      }
    }
    queued = waiting.apply { sortWith(QUEUE_ORDER) }
    paused = queued.mapNotNullTo(HashSet()) { run -> run.id.takeIf { run.queueHeld } }
  }

  fun setup(state: ThreadState): SetupModel? {
    executing?.let { run ->
      return when {
        run.status == RunStatus.Preparing -> SetupModel(run.id, SetupStage.Preparing, run.preparesWorktree)
        run.preparesWorktree -> SetupModel(run.id, SetupStage.Started, worktree = true)
        else -> null
      }
    }
    if (state.meta.archivedAt.isPresent) return null
    val ended = endedSetup(state.items) ?: return null
    val holdsTheQueue = ended.preparesWorktree && !ended.startedAt.isPresent && state.meta.worktreePath == null
    val wentOnWithoutIt = lastSent > ended.completedAt
    if (wentOnWithoutIt && !holdsTheQueue) return null
    return SetupModel(ended.id, if (ended.status == RunStatus.Failed) SetupStage.Failed else SetupStage.Stopped, ended.preparesWorktree, ended.completedAt.msOrNull())
  }

  private fun endedSetup(items: RecordMap<TurnItem>): Run? {
    if (items === setupItems) return setupEnded
    if (stopped.isEmpty()) {
      setupItems = items
      setupEnded = null
      return null
    }
    val prev = setupItems
    if (prev != null) {
      var changed = false
      val incremental =
        items.forEachPutSince(prev) { id ->
          val item = items[id]
          val run = item?.header?.runId?.let(stopped::get)
          if (run != null && item.endsSetup(run.status)) {
            val map = setupItemById ?: HashMap<String, Run>(4).also { setupItemById = it }
            if (map.put(id, run) !== run) changed = true
          } else if (setupItemById?.remove(id) != null) {
            changed = true
          }
        }
      if (incremental) {
        setupItems = items
        if (!changed) return setupEnded
        var latest: Run? = null
        setupItemById?.values?.forEach { run -> if (run.ranAfter(latest)) latest = run }
        setupEnded = latest
        return latest
      }
    }
    var latest: Run? = null
    val found = setupItemById?.apply { clear() }
    var tracked = found
    items.forEach { item ->
      val run = item.header.runId?.let(stopped::get)
      if (run != null && item.endsSetup(run.status)) {
        val map = tracked ?: HashMap<String, Run>(4).also { tracked = it; setupItemById = it }
        map[item.header.id.value] = run
        if (run.ranAfter(latest)) latest = run
      }
    }
    setupItems = items
    setupEnded = latest
    return latest
  }

  private fun TurnItem.endsSetup(status: RunStatus): Boolean =
    if (status == RunStatus.Failed) this is TurnItem.Error && header.status == ItemStatus.Failed && code == WORKSPACE_PREPARATION_FAILURE_CODE
    else this is TurnItem.CommandExecution && header.status == ItemStatus.Interrupted && input == WORKSPACE_PREPARATION_INPUT

  fun workspace(meta: ThreadMeta): ThreadWorkspace {
    if (meta.worktreePath != null) return ThreadWorkspace.Worktree
    val run = ran?.takeIf { it.preparesWorktree } ?: return ThreadWorkspace.Checkout
    return when {
      run.status.isExecuting -> ThreadWorkspace.WorktreeComing
      (run.status == RunStatus.Failed || run.status == RunStatus.Interrupted) && !run.startedAt.isPresent -> ThreadWorkspace.WorktreeMissing
      else -> ThreadWorkspace.Checkout
    }
  }

  fun scanRun(items: RecordMap<TurnItem>) {
    if (items === interruptItems) return
    val run = executing?.id ?: return
    val prev = interruptItems
    if (prev != null) {
      var changed = false
      val incremental =
        items.forEachPutSince(prev) { id ->
          val item = items[id]
          if (item == null || item.header.runId != run) {
            if (activeWorkById?.remove(id) != null) changed = true
            if (interruptItemById?.remove(id) != null) changed = true
            return@forEachPutSince
          }
          if (item is TurnItem.RunInterruptRequest) {
            if (item.header.status != ItemStatus.Cancelled) {
              val map = interruptItemById ?: LinkedHashMap<String, TurnItem.RunInterruptRequest>(2).also { interruptItemById = it }
              if (map.put(id, item) !== item) changed = true
            } else if (interruptItemById?.remove(id) != null) {
              changed = true
            }
          } else if (item.header.status == ItemStatus.Running || item.header.status == ItemStatus.Waiting) {
            val work = workOf(item)
            if (work != null) {
              val map = activeWorkById ?: LinkedHashMap<String, RunningWork>(4).also { activeWorkById = it }
              if (map.put(id, work) != work) changed = true
            } else if (activeWorkById?.remove(id) != null) {
              changed = true
            }
          } else if (activeWorkById?.remove(id) != null) {
            changed = true
          }
        }
      if (incremental) {
        interruptItems = items
        if (!changed) return
        var latest: TurnItem.RunInterruptRequest? = null
        interruptItemById?.values?.forEach { latest = it }
        interruptRequested = latest != null
        interruptUnresponsive = latest?.unresponsiveAt?.isPresent == true
        val workMap = activeWorkById
        val now: List<RunningWork> = if (workMap.isNullOrEmpty()) emptyList() else ArrayList(workMap.values)
        if (now != runWork) runWork = now
        return
      }
    }
    var latest: TurnItem.RunInterruptRequest? = null
    interruptItemById?.clear()
    activeWorkById?.clear()
    items.forEach { item ->
      if (item.header.runId != run) return@forEach
      val id = item.header.id.value
      if (item is TurnItem.RunInterruptRequest) {
        if (item.header.status != ItemStatus.Cancelled) {
          latest = item
          val map = interruptItemById ?: LinkedHashMap<String, TurnItem.RunInterruptRequest>(2).also { interruptItemById = it }
          map[id] = item
        }
      } else if (item.header.status == ItemStatus.Running || item.header.status == ItemStatus.Waiting) {
        workOf(item)?.let {
          val map = activeWorkById ?: LinkedHashMap<String, RunningWork>(4).also { activeWorkById = it }
          map[id] = it
        }
      }
    }
    interruptItems = items
    interruptRequested = latest != null
    interruptUnresponsive = latest?.unresponsiveAt?.isPresent == true
    val workMap = activeWorkById
    val now: List<RunningWork> = if (workMap.isNullOrEmpty()) emptyList() else ArrayList(workMap.values)
    if (now != runWork) runWork = now
  }

  private fun workOf(item: TurnItem): RunningWork? =
    when (item) {
      is TurnItem.CommandExecution -> RunningWork(item.header.id.value, RunningKind.Command, FeedLabels.compact(item.description ?: item.input), item.header.startedAt.msOrNull(), null, needsUser = false)
      is TurnItem.Subagent ->
        RunningWork(
          item.header.id.value, RunningKind.Subagent, FeedLabels.compact(item.header.title?.let(FeedLabels::formatSubagentTitle) ?: item.prompt), item.header.startedAt.msOrNull(), item.childThreadId,
          needsUser = false,
        )
      else -> null
    }

  private companion object {
    val QUEUE_ORDER = compareBy<Run>({ it.queuePosition }, { it.ordinal })

    /** Queued messages can run out of order, so the host goes by when a run ended; one still going is the latest. */
    fun Run.ranAfter(other: Run?): Boolean {
      if (other == null) return true
      val end = completedAt.msOrNull() ?: Long.MAX_VALUE
      val otherEnd = other.completedAt.msOrNull() ?: Long.MAX_VALUE
      return if (end == otherEnd) ordinal > other.ordinal else end > otherEnd
    }
  }
}
