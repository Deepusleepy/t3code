package dev.deepu.fast.core.feed

import dev.deepu.fast.core.markdown.BlockHash
import dev.deepu.fast.core.markdown.StableHasher
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkGroupRow

internal object RowHash {
  fun of(
    row: FeedRow,
    blockHashes: LongArray? = null,
    hasher: StableHasher = StableHasher(),
    foldKeyOverride: String? = row.foldKey,
    hiddenCountOverride: Int = -1,
  ): Long {
    hasher.reset().string(row.key).string(foldKeyOverride)
    when (row) {
      is UserMessageRow -> {
        hasher.int(1).string(row.messageId.value).string(row.text).long(row.sentAtEpochMs).int(row.delivery.ordinal).int(row.attachments.size)
        for (i in row.attachments.indices) {
          val chip = row.attachments[i]
          hasher.string(chip.id).string(chip.name).string(chip.mimeType).bool(chip.isImage)
        }
      }
      is AssistantMessageRow -> blocks(hasher.int(2).string(row.messageId.value).bool(row.streaming), row.blocks, blockHashes)
      is ReasoningRow -> hasher.int(3).string(row.itemId.value).string(row.text).bool(row.streaming).string(row.summary)
      is RunFoldRow -> {
        val hidden = if (hiddenCountOverride >= 0) hiddenCountOverride else row.hiddenRowCount
        hasher.int(4).string(row.runId.value).int(row.kind.ordinal).nullableLong(row.startedAtEpochMs).nullableLong(row.endedAtEpochMs)
          .int(hidden).int(row.agentCount)
      }
      is WorkGroupRow -> {
        hasher.int(5).string(row.summary).bool(row.live).bool(row.failed).int(row.entries.size)
        for (i in row.entries.indices) {
          val entry = row.entries[i]
          hasher.string(entry.itemId.value).int(entry.kind.ordinal).string(entry.label).string(entry.detail).bool(entry.live).bool(entry.failed)
            .nullableInt(entry.exitCode)
        }
      }
      is SubagentRow ->
        hasher.int(6).string(row.itemId.value).string(row.title).string(row.providerInstanceId).int(row.status.ordinal)
          .nullableLong(row.startedAtEpochMs).nullableLong(row.endedAtEpochMs)
      is PlanRow -> blocks(hasher.int(7).string(row.itemId.value).bool(row.streaming), row.blocks, blockHashes)
      is ErrorRow -> hasher.int(8).string(row.itemId.value).string(row.failureClass).string(row.message).nullableLong(row.atEpochMs)
      is NoticeRow -> hasher.int(9).string(row.itemId.value).int(row.level.ordinal).string(row.text)
      is DividerRow -> hasher.int(10).int(row.kind.ordinal).string(row.label).bool(row.active).bool(row.failed)
      is UnsupportedRow -> hasher.int(11).string(row.itemId.value).string(row.itemType).string(row.title)
    }
    return hasher.finish()
  }

  private fun blocks(hasher: StableHasher, blocks: List<MdBlock>, cached: LongArray?) {
    hasher.int(blocks.size)
    if (cached != null && cached.size == blocks.size) {
      for (index in blocks.indices) hasher.long(cached[index])
    } else {
      for (index in blocks.indices) hasher.long(BlockHash.of(blocks[index]))
    }
  }
}
