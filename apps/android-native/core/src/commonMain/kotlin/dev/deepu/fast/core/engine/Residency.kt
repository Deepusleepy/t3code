package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.HistoryPage
import dev.deepu.fast.core.domain.ItemRef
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

  fun dropFarPages(state: ThreadState, targetBytes: Long): ThreadState? {
    val pages = state.timeline.pages
    if (pages.size < 2 || pages.first().cursor == null || protectsRequest(state, pages.first())) return null
    var bytes = HeapCost.rawBytes(state)
    if (HeapCost.withHeadroom(bytes) <= targetBytes) return null
    val items = state.items.Removals()
    val inherited = state.deps.inherited.Removals()
    val messages = state.messages.Removals()
    val subagents = state.deps.subagents.Removals()
    var count = 0

    fun removeMessage(id: String) {
      val message = messages.remove(id) ?: return
      bytes -= HeapCost.messageBytes(message) + HeapCost.removedRecordBytes(messages.remaining)
    }

    fun unsharedBytes(records: RecordMap<TurnItem>, dropped: RecordMap<TurnItem>.Removals): Long {
      var extra = 0L
      records.forEachEntry { id, item ->
        val messageId = when (item) {
          is TurnItem.UserMessage -> item.messageId.value
          is TurnItem.AssistantMessage -> item.messageId.value
          else -> return@forEachEntry
        }
        if (messageId in messages && id !in dropped) {
          extra += HeapCost.itemBytes(item, RecordMap.empty()) - HeapCost.itemBytes(item, state.messages)
        }
      }
      return extra
    }

    fun withinBudget(): Boolean {
      if (HeapCost.withHeadroom(bytes) > targetBytes) return false
      if (messages.remaining == state.messages.size) return true
      val extra = unsharedBytes(state.items, items) + unsharedBytes(state.deps.inherited, inherited)
      return HeapCost.withHeadroom(bytes + extra) <= targetBytes
    }

    while (count < pages.lastIndex) {
      val page = pages[count]
      if (count > 0 && (page.cursor == null || protectsRequest(state, page))) break
      bytes -= HeapCost.pageBytes(page.size)
      for (index in 0 until page.size) {
        val id = page.itemIdAt(index)
        if (!page.isLocalAt(index) || page.sourceAt(index) != state.meta.id.value) {
          val item = inherited.remove(id) ?: continue
          bytes -= HeapCost.itemBytes(item, state.messages) + HeapCost.removedRecordBytes(inherited.remaining)
          continue
        }
        val item = items.remove(id) ?: continue
        bytes -= HeapCost.itemBytes(item, state.messages) + HeapCost.removedRecordBytes(items.remaining)
        when (item) {
          is TurnItem.UserMessage -> removeMessage(item.messageId.value)
          is TurnItem.AssistantMessage -> removeMessage(item.messageId.value)
          is TurnItem.Subagent -> if (subagents.remove(item.subagentId) != null) {
            bytes -= HeapCost.SUBAGENT_BYTES + HeapCost.removedRecordBytes(subagents.remaining)
          }
          else -> Unit
        }
      }
      count++
      if (withinBudget()) break
    }
    if (count == 0) return null
    return state.copy(
      items = items.build(),
      messages = messages.build(),
      deps = state.deps.copy(subagents = subagents.build(), inherited = inherited.build()),
      timeline = Timeline(pages[count - 1].cursor, LoadState.Idle, pages.drop(count), state.timeline.gap),
    )
  }

  private fun protectsRequest(state: ThreadState, page: Page): Boolean {
    if (state.requests.isEmpty) return false
    for (index in 0 until page.size) {
      if (!page.isLocalAt(index) || page.sourceAt(index) != state.meta.id.value) continue
      val item = state.items[page.itemIdAt(index)] ?: continue
      if (awaitsUser(state, item)) return true
    }
    return false
  }

  fun paintTail(state: ThreadState, rows: Int = PAINT_ROWS): ThreadState {
    val pages = state.timeline.pages
    val size = pages.sumOf { it.size }
    if (
      size <= rows && !state.timeline.isPartial && state.deps.attempts.isEmpty && state.deps.checkpoints.isEmpty && state.deps.plans.isEmpty &&
        state.runs.size <= rows && state.requests.isEmpty
    ) {
      return state
    }
    val tail = ArrayList<ItemRef>(minOf(size, rows))
    var skip = (size - rows).coerceAtLeast(0)
    for (page in pages) {
      for (index in skip until page.size) tail.add(page.refs[index])
      skip = (skip - page.size).coerceAtLeast(0)
    }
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
