package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ItemId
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
    var items = state.items
    var inherited = state.deps.inherited
    var messages = state.messages
    var subagents = state.deps.subagents
    for (ref in far.refs) {
      val id = ref.item.value
      if (!(ref.isLocal && ref.source == state.meta.id)) {
        inherited = inherited.remove(id)
        continue
      }
      val item = items[id] ?: continue
      if (awaitsUser(state, item)) return null
      items = items.remove(id)
      when (item) {
        is TurnItem.UserMessage -> messages = messages.remove(item.messageId.value)
        is TurnItem.AssistantMessage -> messages = messages.remove(item.messageId.value)
        is TurnItem.Subagent -> subagents = subagents.remove(item.subagentId)
        else -> Unit
      }
    }
    return state.copy(
      items = items,
      messages = messages,
      deps = state.deps.copy(inherited = inherited, subagents = subagents),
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
