package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import kotlinx.serialization.json.JsonPrimitive

/** The request text of each stream and fill, in the host's own key names. */
internal object SubscribeWire {
  const val THREAD = "orchestration.subscribeThread"
  const val SHELL = "orchestration.subscribeShell"
  const val CONFIG = "server.getConfig"
  const val PROTOCOL_HEADER = "x-t3-orchestration-protocol"

  fun thread(thread: ThreadId, after: Seq, optIns: OptInSet): String =
    buildString(192) {
      append("{\"threadId\":").append(JsonPrimitive(thread.value).toString())
      if (after.isKnown) append(",\"afterSequence\":").append(after.value)
      flags(OptInStream.Thread, optIns)
      append('}')
    }

  fun shell(after: Seq, optIns: OptInSet): String =
    buildString(128) {
      append('{')
      if (after.isKnown) append("\"afterSequence\":").append(after.value)
      flags(OptInStream.Shell, optIns)
      append('}')
    }

  /** The path and query of the page of older history before [cursor], asking for the lossless forms in [optIns]. */
  fun historyPath(thread: ThreadId, cursor: String, optIns: OptInSet): String =
    buildString(160) {
      append("/api/orchestration/threads/").append(encodeSegment(thread.value)).append("/history?cursor=").append(encodeSegment(cursor)).append("&view=activity")
      if (OptIn.ThreadCompactIds in optIns) append("&compactIds=1")
      if (OptIn.DedupedBodies in optIns) append("&dedupeBodies=1")
    }

  private fun StringBuilder.flags(stream: OptInStream, optIns: OptInSet) {
    for (flag in OptIn.entries) {
      if (flag.stream != stream || flag !in optIns) continue
      if (length > 1) append(',')
      append('"').append(flag.wireKey).append("\":true")
    }
  }

  private fun encodeSegment(value: String): String {
    val bytes = value.encodeToByteArray()
    val out = StringBuilder(bytes.size + 8)
    for (byte in bytes) {
      val unit = byte.toInt() and 0xFF
      val char = unit.toChar()
      if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '-' || char == '_' || char == '.' || char == '~') {
        out.append(char)
      } else {
        out.append('%').append(HEX[unit shr 4]).append(HEX[unit and 0xF])
      }
    }
    return out.toString()
  }

  private const val HEX = "0123456789ABCDEF"
}
