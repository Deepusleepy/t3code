package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.ThreadPresenter

internal object HeapCost {
  fun stateBytes(state: ThreadState): Long = withHeadroom(rawBytes(state))

  fun rawBytes(state: ThreadState): Long {
    var total = THREAD_BASE_BYTES
    val runs = state.runs
    total += recordMapBytes(runs.size) + runs.size * RUN_BYTES
    runs.forEach { run -> total += stringBytes(run.id.value.length) }

    val messages = state.messages
    total += recordMapBytes(messages.size)
    messages.forEach { total += messageBytes(it) }

    total += itemsBytes(state.items, messages)
    total += recordMapBytes(state.requests.size) + state.requests.size * REQUEST_BYTES

    val deps = state.deps
    total += recordMapBytes(deps.attempts.size) + deps.attempts.size * ATTEMPT_BYTES
    total += recordMapBytes(deps.subagents.size) + deps.subagents.size * SUBAGENT_BYTES
    total += recordMapBytes(deps.plans.size) + deps.plans.size * PLAN_BYTES
    deps.plans.forEach { plan -> total += stringBytes(plan.markdown.length) }
    total += recordMapBytes(deps.checkpoints.size) + deps.checkpoints.size * CHECKPOINT_BYTES
    if (!deps.inherited.isEmpty) total += itemsBytes(deps.inherited, messages)

    for (page in state.timeline.pages) total += pageBytes(page.size)
    val meta = state.meta
    total += stringBytes(meta.title.length) + stringBytes(meta.providerInstanceId.length) + stringBytes(meta.model.length)
    meta.options?.forEach { option ->
      total += 48L + stringBytes(option.id.length)
      (option.value as? OptionValue.Text)?.let { total += stringBytes(it.text.length) }
    }
    return total
  }

  fun presentedBytes(presenter: ThreadPresenter): Long =
    presenter.window.bytes + withHeadroom(presenter.rowCount.toLong() * PRESENTED_ROW_BYTES + presenter.foregroundCacheBytes())

  fun withHeadroom(bytes: Long): Long = bytes + (bytes * HEADROOM_PERCENT) / 100L

  private fun itemsBytes(items: RecordMap<TurnItem>, messages: RecordMap<Message>): Long {
    var total = recordMapBytes(items.size)
    items.forEach { total += itemBytes(it, messages) }
    return total
  }

  fun messageBytes(msg: Message): Long =
    MESSAGE_BYTES + stringBytes(msg.id.value.length) + stringBytes(msg.textLength) +
      (if (msg.holdsTextChunks) TEXT_CHUNKS_BYTES else 0L) + msg.attachments.size * ATTACHMENT_BYTES

  fun itemBytes(item: TurnItem, messages: RecordMap<Message>): Long =
    ITEM_HEADER_BYTES + stringBytes(item.header.id.value.length) +
      when (item) {
        is TurnItem.UserMessage -> {
          val shared = messages[item.messageId.value]?.rawString() === item.text
          USER_ITEM_BYTES + (if (shared) 0L else stringBytes(item.text.length)) + item.attachments.size * ATTACHMENT_BYTES
        }
        is TurnItem.AssistantMessage -> {
          val msg = messages[item.messageId.value]
          val shared = msg != null && msg.holdsTextChunks && msg.text === item.text
          ASSISTANT_ITEM_BYTES + (if (shared) 0L else TEXT_CHUNKS_BYTES + stringBytes(item.text.length))
        }
        is TurnItem.Reasoning -> OTHER_ITEM_BYTES + TEXT_CHUNKS_BYTES + stringBytes(item.text.length)
        is TurnItem.ProposedPlan -> OTHER_ITEM_BYTES + TEXT_CHUNKS_BYTES + stringBytes(item.markdown.length)
        is TurnItem.CommandExecution -> OTHER_ITEM_BYTES + stringBytes(item.input.length)
        is TurnItem.FileChange -> OTHER_ITEM_BYTES + stringBytes(item.fileName.length) + item.paths.size * 48L
        is TurnItem.Error -> OTHER_ITEM_BYTES + stringBytes(item.message.length)
        is TurnItem.SystemNotice -> OTHER_ITEM_BYTES + stringBytes(item.message.length)
        is TurnItem.Subagent -> OTHER_ITEM_BYTES + stringBytes(item.prompt.length) + (item.result?.let { stringBytes(it.length) } ?: 0L)
        is TurnItem.DynamicTool -> OTHER_ITEM_BYTES + (item.input?.text?.let { stringBytes(it.length) } ?: 0L)
        else -> OTHER_ITEM_BYTES
      }

  fun pageBytes(size: Int): Long = PAGE_BYTES + size * COMPACT_REF_BYTES

  fun removedRecordBytes(remaining: Int): Long = recordMapBytes(remaining + 1) - recordMapBytes(remaining)

  private fun recordMapBytes(size: Int): Long = if (size == 0) 0L else 64L + size * 12L

  private fun stringBytes(length: Int): Long = if (length == 0) 0L else 40L + ((length + 7) and 7.inv()).toLong()

  private const val THREAD_BASE_BYTES = 8_192L
  private const val RUN_BYTES = 48L
  private const val MESSAGE_BYTES = 48L
  private const val TEXT_CHUNKS_BYTES = 24L
  private const val ATTACHMENT_BYTES = 128L
  private const val ITEM_HEADER_BYTES = 40L
  private const val USER_ITEM_BYTES = 32L
  private const val ASSISTANT_ITEM_BYTES = 32L
  private const val OTHER_ITEM_BYTES = 48L
  private const val REQUEST_BYTES = 96L
  private const val ATTEMPT_BYTES = 48L
  const val SUBAGENT_BYTES = 96L
  private const val PLAN_BYTES = 64L
  private const val CHECKPOINT_BYTES = 64L
  private const val COMPACT_REF_BYTES = 10L
  private const val PAGE_BYTES = 64L
  private const val PRESENTED_ROW_BYTES = 40L
  private const val HEADROOM_PERCENT = 7L
}
