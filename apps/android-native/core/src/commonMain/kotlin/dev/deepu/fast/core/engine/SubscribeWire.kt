package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.wire.JsonWriter

internal object SubscribeWire {
  const val THREAD = "orchestration.subscribeThread"
  const val SHELL = "orchestration.subscribeShell"
  const val CONFIG = "server.getConfig"
  const val CONFIG_STREAM = "subscribeServerConfig"
  const val PROTOCOL_HEADER = "x-t3-orchestration-protocol"

  fun config(knownDigest: String?): String =
    if (knownDigest == null) {
      CONFIG_STREAM_BASE_END
    } else {
      buildString(CONFIG_STREAM_BASE.length + knownDigest.length + 24) {
        append(CONFIG_STREAM_BASE)
        append(",\"knownConfigDigest\":")
        JsonWriter.quote(this, knownDigest)
        append('}')
      }
    }

  private const val CONFIG_STREAM_BASE =
    "{\"omitKeybindings\":true,\"workspaceSnapshotsOnDemand\":true,\"providerCatalogsOnDemand\":true,\"providerCatalogDigests\":true,\"modelCapabilityProfiles\":true,\"checkStampDeltas\":true,\"providerStatusDeltas\":true,\"discoveryDeltas\":true"
  private const val CONFIG_STREAM_BASE_END = "$CONFIG_STREAM_BASE}"

  fun thread(thread: ThreadId, after: Seq, optIns: OptInSet, eventLogId: String? = null, background: Boolean = false): String =
    buildString(192) {
      append("{\"threadId\":")
      JsonWriter.quote(this, thread.value)
      if (after.isKnown) append(",\"afterSequence\":").append(after.value)
      if (after.isKnown && eventLogId != null) logId(eventLogId)
      flags(OptInStream.Thread, optIns)
      if (background) append(",\"background\":true")
      append('}')
    }

  fun shell(
    after: Seq,
    optIns: OptInSet,
    eventLogId: String? = null,
    omitOlderDelegatedTasks: Boolean = false,
    knownProjectIdentities: String? = null,
  ): String =
    buildString(128) {
      append('{')
      if (after.isKnown) append("\"afterSequence\":").append(after.value)
      if (after.isKnown && eventLogId != null) logId(eventLogId)
      flags(OptInStream.Shell, optIns)
      if (omitOlderDelegatedTasks) {
        if (length > 1) append(',')
        append("\"omitOlderDelegatedTasks\":true")
      }
      if (after.isKnown && !knownProjectIdentities.isNullOrEmpty()) {
        if (length > 1) append(',')
        append("\"knownProjectIdentities\":")
        JsonWriter.quote(this, knownProjectIdentities)
      }
      append('}')
    }

  private fun StringBuilder.logId(id: String) {
    append(",\"eventLogId\":")
    JsonWriter.quote(this, id)
  }

  fun shellPath(after: Seq, eventLogId: String?, optIns: OptInSet = OptInSet.None): String =
    buildString {
      append("/api/orchestration/shell")
      var sep = '?'
      fun param(name: String, value: String) {
        append(sep).append(name).append('=').append(value)
        sep = '&'
      }
      if (after.isKnown) {
        param("resumeFrom", after.value.toString())
        if (eventLogId != null) param("eventLogId", encodeSegment(eventLogId))
      }
      if (OptIn.OmitIdleSubagents in optIns) param("omitIdleSubagents", "1")
      if (OptIn.OmitOlderSettled in optIns) {
        param("omitOlderSettled", "1")
        param("omitOlderDelegatedTasks", "1")
      }
      if (OptIn.CompactShell in optIns) param("compactShell", "1")
      if (OptIn.ShellCompactIds in optIns) param("compactIds", "1")
    }

  fun historyPath(thread: ThreadId, cursor: String, optIns: OptInSet): String =
    buildString(160) {
      append("/api/orchestration/threads/").append(encodeSegment(thread.value)).append("/history?cursor=").append(encodeSegment(cursor)).append("&view=activity")
      if (OptIn.ThreadCompactIds in optIns) append("&compactIds=1")
      if (OptIn.DedupedBodies in optIns) append("&dedupeBodies=1")
      if (OptIn.CompactItemBodies in optIns) append("&compactItemBodies=1")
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
