package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.domain.Timestamp

internal fun Timestamp.msOrNull(): Long? = if (isPresent) epochMs else null

internal val ItemHeader.startedAtMs: Long?
  get() = startedAt.msOrNull()

internal val ItemHeader.updatedAtMs: Long?
  get() = updatedAt.msOrNull()

internal val ItemHeader.completedAtMs: Long?
  get() = completedAt.msOrNull()

internal val ItemHeader.createdAtMs: Long?
  get() = startedAtMs ?: updatedAtMs

internal fun TextChunks.isBlankText(): Boolean {
  for (chunk in chunks) if (chunk.isNotBlank()) return false
  return tail.isBlank()
}
