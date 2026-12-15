package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TurnItem

/**
 * What a resident thread may give up without losing anything a replay cannot bring back. A page is
 * dropped whole, from the far edge only, back to the cursor the server issued for it, so the window
 * never gets a hole.
 */
internal object Residency {
  /** Rows a cold reopen paints before the host answers. */
  const val PAINT_ROWS = 80

  private data class RowKey(val source: ThreadId, val item: ItemId)

  /**
   * [merged] is a thread right after [reply] was merged under [cursor]. The reducer files every row
   * up to the reply's last new row under that cursor, including rows held earlier that the reply never
   * carried. Asking the cursor again cannot restore those, so such a page gives up its cursor and
   * stays for as long as the window does.
   */
  fun pinUnreplayable(merged: ThreadState, reply: HistoryPage, cursor: String): ThreadState {
    val pages = merged.timeline.pages
    val filed = pages.firstOrNull() ?: return merged
    if (filed.cursor != cursor) return merged
    val carried = HashSet<RowKey>(reply.rows.size * 2)
    for (row in reply.rows) carried += RowKey(row.source, row.item)
    if (filed.refs.all { RowKey(it.source, it.item) in carried }) return merged
    val pinned = ArrayList<Page>(pages.size)
    pinned += Page(null, filed.refs)
    for (index in 1 until pages.size) pinned += pages[index]
    return merged.copy(timeline = merged.timeline.copy(pages = pinned))
  }

  /** True when fetched history is held beyond the live window, so a fresh window would be smaller. */
  fun holdsHistory(state: ThreadState): Boolean = state.timeline.pages.size > 1

  /**
   * [state] without its farthest page and the records only that page showed, or null when that page
   * cannot be asked for again: it is the live window, it was pinned, or it shows a request that still
   * waits for the user.
   */
  fun dropFarPage(state: ThreadState): ThreadState? {
    val pages = state.timeline.pages
    if (pages.size < 2) return null
    val far = pages[0]
    val cursor = far.cursor ?: return null
    val refs = far.refs
    val droppedItems = HashSet<String>(refs.size * 2)
    var droppedInherited: HashSet<String>? = null
    var droppedMessages: HashSet<String>? = null
    var droppedSubagents: HashSet<String>? = null
    var candidatePlans: HashSet<String>? = null
    var candidateCheckpoints: HashSet<String>? = null
    var candidateRuns: HashSet<RunId>? = null
    val ownThread = state.meta.id
    val hasAttempts = !state.deps.attempts.isEmpty
    val hasPlans = !state.deps.plans.isEmpty
    val hasCheckpoints = !state.deps.checkpoints.isEmpty
    for (index in refs.indices) {
      val ref = refs[index]
      val id = ref.item.value
      if (!(ref.isLocal && ref.source == ownThread)) {
        (droppedInherited ?: HashSet<String>().also { droppedInherited = it }).add(id)
        continue
      }
      val item = state.items[id] ?: continue
      if (awaitsUser(state, item)) return null
      droppedItems.add(id)
      if (hasAttempts) {
        val runId = item.header.runId
        if (runId != null && !isActiveRun(state, runId)) {
          (candidateRuns ?: HashSet<RunId>().also { candidateRuns = it }).add(runId)
        }
      }
      when (item) {
        is TurnItem.UserMessage -> (droppedMessages ?: HashSet<String>().also { droppedMessages = it }).add(item.messageId.value)
        is TurnItem.AssistantMessage -> (droppedMessages ?: HashSet<String>().also { droppedMessages = it }).add(item.messageId.value)
        is TurnItem.Subagent -> (droppedSubagents ?: HashSet<String>().also { droppedSubagents = it }).add(item.subagentId)
        is TurnItem.ProposedPlan -> {
          val plan = if (hasPlans) state.deps.plans[item.planId] else null
          if (plan != null && !(plan.acceptsDeltas && isActiveRun(state, item.header.runId))) {
            (candidatePlans ?: HashSet<String>().also { candidatePlans = it }).add(item.planId)
          }
        }
        is TurnItem.TodoList -> {
          val plan = if (hasPlans) state.deps.plans[item.planId] else null
          if (plan != null && !(plan.acceptsDeltas && isActiveRun(state, item.header.runId))) {
            (candidatePlans ?: HashSet<String>().also { candidatePlans = it }).add(item.planId)
          }
        }
        is TurnItem.Checkpoint -> {
          if (hasCheckpoints && item.checkpointId in state.deps.checkpoints) {
            (candidateCheckpoints ?: HashSet<String>().also { candidateCheckpoints = it }).add(item.checkpointId)
          }
        }
        else -> Unit
      }
    }
    val items = state.items.removeAll(droppedItems)
    val inherited = if (droppedInherited == null) state.deps.inherited else state.deps.inherited.removeAll(droppedInherited)
    val messages = if (droppedMessages == null) state.messages else state.messages.removeAll(droppedMessages)
    val subagents = if (droppedSubagents == null) state.deps.subagents else state.deps.subagents.removeAll(droppedSubagents)
    val pruneRuns =
      if (candidateRuns == null) {
        null
      } else {
        var matched: HashSet<RunId>? = null
        state.deps.attempts.forEach { attempt ->
          if (attempt.runId in candidateRuns) (matched ?: HashSet<RunId>().also { matched = it }).add(attempt.runId)
        }
        matched
      }
    val prunePlans = candidatePlans
    val pruneCheckpoints = candidateCheckpoints
    if (prunePlans != null || pruneCheckpoints != null || pruneRuns != null) {
      items.any { kept ->
        if (pruneRuns != null) {
          val runId = kept.header.runId
          if (runId != null) pruneRuns.remove(runId)
        }
        when (kept) {
          is TurnItem.ProposedPlan -> prunePlans?.remove(kept.planId)
          is TurnItem.TodoList -> prunePlans?.remove(kept.planId)
          is TurnItem.Checkpoint -> pruneCheckpoints?.remove(kept.checkpointId)
          else -> Unit
        }
        (prunePlans == null || prunePlans.isEmpty()) &&
          (pruneCheckpoints == null || pruneCheckpoints.isEmpty()) &&
          (pruneRuns == null || pruneRuns.isEmpty())
      }
    }
    val plans = if (prunePlans.isNullOrEmpty()) state.deps.plans else state.deps.plans.removeAll(prunePlans)
    val checkpoints = if (pruneCheckpoints.isNullOrEmpty()) state.deps.checkpoints else state.deps.checkpoints.removeAll(pruneCheckpoints)
    val attempts =
      if (pruneRuns.isNullOrEmpty()) {
        state.deps.attempts
      } else {
        val droppedAttempts = HashSet<String>()
        state.deps.attempts.forEach { if (it.runId in pruneRuns) droppedAttempts.add(it.id) }
        state.deps.attempts.removeAll(droppedAttempts)
      }
    return state.copy(
      items = items,
      messages = messages,
      deps = state.deps.copy(attempts = attempts, subagents = subagents, plans = plans, checkpoints = checkpoints, inherited = inherited),
      timeline = Timeline(cursor, LoadState.Idle, pages.subList(1, pages.size).toList(), state.timeline.gap),
    )
  }

  /**
   * The last [rows] rows of [state] with only the records they show. It is for display before the
   * host answers and is never a base: it has no older cursor and its window says nothing about what
   * came before.
   */
  fun paintTail(state: ThreadState, rows: Int = PAINT_ROWS): ThreadState {
    val all = state.timeline.refs()
    if (all.size <= rows && !state.timeline.isPartial) return state
    val tail = if (all.size <= rows) all else all.subList(all.size - rows, all.size).toList()
    val items = LinkedHashMap<String, TurnItem>(tail.size * 2)
    val inherited = LinkedHashMap<String, TurnItem>()
    val messages = LinkedHashMap<String, Message>()
    val subagents = LinkedHashMap<String, Subagent>()
    for (ref in tail) {
      val id = ref.item.value
      val item = state.item(ref) ?: continue
      if (ref.isLocal && ref.source == state.meta.id) items[id] = item else inherited[id] = item
      when (item) {
        is TurnItem.UserMessage -> state.messages[item.messageId.value]?.let { messages[item.messageId.value] = it }
        is TurnItem.AssistantMessage -> state.messages[item.messageId.value]?.let { messages[item.messageId.value] = it }
        is TurnItem.Subagent -> state.deps.subagents[item.subagentId]?.let { subagents[item.subagentId] = it }
        else -> Unit
      }
    }
    return state.copy(
      items = RecordMap.owning(items),
      messages = RecordMap.owning(messages),
      deps = state.deps.copy(inherited = RecordMap.owning(inherited), subagents = RecordMap.owning(subagents)),
      timeline = Timeline(null, LoadState.Idle, listOf(Page(null, tail)), null),
    )
  }

  private fun isActiveRun(state: ThreadState, runId: RunId?): Boolean = runId != null && state.runs[runId.value]?.status?.isActive == true

  private fun awaitsUser(state: ThreadState, item: TurnItem): Boolean {
    val request =
      when (item) {
        is TurnItem.ApprovalRequest -> item.requestId
        is TurnItem.UserInputRequest -> item.requestId
        else -> return false
      }
    return state.requests[request.value]?.status == RequestStatus.Pending
  }
}
