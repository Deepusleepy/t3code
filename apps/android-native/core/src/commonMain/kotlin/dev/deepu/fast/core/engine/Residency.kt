package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TurnItem

internal object Residency {
  const val PAINT_ROWS = 80

  private data class RowKey(val source: ThreadId, val item: ItemId)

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

  fun holdsHistory(state: ThreadState): Boolean = state.timeline.pages.size > 1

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
    val ownThread = state.meta.id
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
      when (item) {
        is TurnItem.UserMessage -> (droppedMessages ?: HashSet<String>().also { droppedMessages = it }).add(item.messageId.value)
        is TurnItem.AssistantMessage -> (droppedMessages ?: HashSet<String>().also { droppedMessages = it }).add(item.messageId.value)
        is TurnItem.Subagent -> (droppedSubagents ?: HashSet<String>().also { droppedSubagents = it }).add(item.subagentId)
        else -> Unit
      }
    }
    val items = state.items.removeAll(droppedItems)
    val inherited = if (droppedInherited == null) state.deps.inherited else state.deps.inherited.removeAll(droppedInherited)
    val messages = if (droppedMessages == null) state.messages else state.messages.removeAll(droppedMessages)
    val subagents = if (droppedSubagents == null) state.deps.subagents else state.deps.subagents.removeAll(droppedSubagents)
    return state.copy(
      items = items,
      messages = messages,
      deps = state.deps.copy(subagents = subagents, inherited = inherited),
      timeline = Timeline(cursor, LoadState.Idle, pages.subList(1, pages.size).toList(), state.timeline.gap),
    )
  }

  fun paintTail(state: ThreadState, rows: Int = PAINT_ROWS): ThreadState {
    val all = state.timeline.refs()
    if (
      all.size <= rows && !state.timeline.isPartial && state.deps.attempts.isEmpty && state.deps.checkpoints.isEmpty && state.deps.plans.isEmpty &&
        state.runs.size <= rows && state.requests.isEmpty
    ) {
      return state
    }
    val tail = if (all.size <= rows) all else all.subList(all.size - rows, all.size).toList()
    val items = LinkedHashMap<String, TurnItem>(tail.size * 2)
    val inherited = LinkedHashMap<String, TurnItem>()
    val messages = LinkedHashMap<String, Message>()
    val subagents = LinkedHashMap<String, Subagent>()
    val runs = LinkedHashMap<String, Run>()
    val requests = LinkedHashMap<String, RuntimeRequest>()
    for (ref in tail) {
      val id = ref.item.value
      val item = state.item(ref) ?: continue
      if (ref.isLocal && ref.source == state.meta.id) items[id] = item else inherited[id] = item
      item.header.runId?.value?.let { runId -> state.runs[runId]?.let { runs[runId] = it } }
      when (item) {
        is TurnItem.UserMessage -> state.messages[item.messageId.value]?.let { messages[item.messageId.value] = it }
        is TurnItem.AssistantMessage -> state.messages[item.messageId.value]?.let { messages[item.messageId.value] = it }
        is TurnItem.Subagent -> state.deps.subagents[item.subagentId]?.let { subagents[item.subagentId] = it }
        is TurnItem.ApprovalRequest -> state.requests[item.requestId.value]?.let { requests[item.requestId.value] = it }
        is TurnItem.UserInputRequest -> state.requests[item.requestId.value]?.let { requests[item.requestId.value] = it }
        else -> Unit
      }
    }
    var latestRun: Run? = null
    var latestTerminal: Run? = null
    state.runs.forEach { run ->
      if (latestRun == null || run.ordinal > latestRun!!.ordinal) latestRun = run
      if (run.status.isActive) runs[run.id.value] = run
      if (run.status == RunStatus.Queued) state.messages[run.userMessageId.value]?.let { messages[it.id.value] = it }
      if (run.status.isTerminal && (latestTerminal == null || run.ordinal > latestTerminal!!.ordinal)) latestTerminal = run
    }
    latestRun?.let { runs[it.id.value] = it }
    latestTerminal?.let { runs[it.id.value] = it }
    state.requests.forEach { request -> if (request.status == RequestStatus.Pending) requests[request.id.value] = request }
    return state.copy(
      runs = RecordMap.owning(runs),
      items = RecordMap.owning(items),
      messages = RecordMap.owning(messages),
      requests = RecordMap.owning(requests),
      deps =
        state.deps.copy(
          attempts = RecordMap.empty(),
          subagents = RecordMap.owning(subagents),
          plans = RecordMap.empty(),
          checkpoints = RecordMap.empty(),
          inherited = RecordMap.owning(inherited),
        ),
      timeline = Timeline(null, LoadState.Idle, listOf(Page(null, tail)), null),
    )
  }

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
