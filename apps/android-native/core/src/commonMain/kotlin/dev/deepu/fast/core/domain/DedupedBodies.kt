package dev.deepu.fast.core.domain

import kotlin.jvm.JvmInline

/**
 * Which bodies a record arrived without because the host had already sent them on another record.
 * Whoever holds that record copies the body back before the item is stored.
 */
@JvmInline
value class Omission(val bits: Int) {
  val isNone: Boolean
    get() = bits == 0

  val text: Boolean
    get() = bits and TEXT != 0

  val files: Boolean
    get() = bits and FILES != 0

  val prompt: Boolean
    get() = bits and PROMPT != 0

  val result: Boolean
    get() = bits and RESULT != 0

  companion object {
    const val TEXT = 1
    const val FILES = 2
    const val PROMPT = 4
    const val RESULT = 8
    val None = Omission(0)

    /** A clipped prompt left empty or a clipped result left null is a body the host deduplicated, not a preview. */
    fun of(prompt: String, promptDetail: Detail, result: String?, resultDetail: Detail): Omission =
      Omission((if (promptDetail != Detail.Full && prompt.isEmpty()) PROMPT else 0) or (if (resultDetail != Detail.Full && result == null) RESULT else 0))

    fun of(item: TurnItem.Subagent): Omission = of(item.prompt, item.promptDetail, item.result, item.resultDetail)

    fun of(record: Subagent): Omission = of(record.prompt, record.promptDetail, record.result, record.resultDetail)
  }
}

/**
 * The client half of the host's body deduplication. Each rule mirrors the host's: only a body equal
 * to the record's was blanked, so the copy is exact. A source that is missing leaves the item as sent.
 */
object DedupedBodies {
  /** Null when [item] needs a message text that [messageText] cannot supply. */
  fun restore(
    item: TurnItem,
    omission: Omission,
    messageText: (String) -> TextChunks?,
    checkpoint: (String) -> Checkpoint?,
    subagent: (String) -> Subagent?,
  ): TurnItem? =
    when (item) {
      is TurnItem.UserMessage -> if (!omission.text) item else messageText(item.messageId.value)?.let { item.copy(text = it.toString()) }
      is TurnItem.AssistantMessage -> if (!omission.text) item else messageText(item.messageId.value)?.let { item.copy(text = it) }
      is TurnItem.Checkpoint -> if (!omission.files) item else restoreFiles(item, checkpoint(item.checkpointId))
      is TurnItem.Subagent -> if (!omission.prompt && !omission.result) item else restoreSubagentItem(item, omission, subagent(item.subagentId))
      else -> item
    }

  private fun restoreFiles(item: TurnItem.Checkpoint, record: Checkpoint?): TurnItem.Checkpoint {
    val files = record?.files ?: return item
    val total = item.total
    if (files.isEmpty() && (total?.count ?: 0) > 0) return item
    if (total != null && files.size < total.count) return item.copy(files = files)
    return item.copy(files = files, total = null, detail = Detail.Full)
  }

  private fun restoreSubagentItem(item: TurnItem.Subagent, omission: Omission, record: Subagent?): TurnItem.Subagent {
    if (record == null) return item
    val bodies = Subagent(item.subagentId, null, item.header.status, item.childThreadId, item.prompt, item.promptDetail, item.result, item.resultDetail)
    val restored = restore(bodies, omission, record)
    if (restored === bodies) return item
    return item.copy(prompt = restored.prompt, promptDetail = restored.promptDetail, result = restored.result, resultDetail = restored.resultDetail)
  }

  /** A repeated `subagent.updated` blanks bodies equal to the record the client already holds. */
  fun restore(value: Subagent, previous: Subagent?): Subagent = restore(value, Omission.of(value), previous)

  private fun restore(value: Subagent, omission: Omission, previous: Subagent?): Subagent {
    if (previous == null) return value
    val restorePrompt = omission.prompt && previous.prompt.isNotEmpty()
    val restoreResult = omission.result && previous.result != null
    if (!restorePrompt && !restoreResult) return value
    return value.copy(
      prompt = if (restorePrompt) previous.prompt else value.prompt,
      promptDetail = if (restorePrompt) previous.promptDetail else value.promptDetail,
      result = if (restoreResult) previous.result else value.result,
      resultDetail = if (restoreResult) previous.resultDetail else value.resultDetail,
    )
  }
}
