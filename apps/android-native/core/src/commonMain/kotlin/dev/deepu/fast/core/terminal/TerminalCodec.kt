package dev.deepu.fast.core.terminal

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers

data class TerminalKey(val threadId: ThreadId, val terminalId: String = "term-1") {
  init {
    require(threadId.value.isNotBlank() && threadId.value == threadId.value.trim())
    require(terminalId.isNotBlank() && terminalId == terminalId.trim() && terminalId.length <= 128)
  }
}

data class TerminalLaunch(
  val cwd: String? = null,
  val worktreePath: String? = null,
  val size: TerminalSize? = null,
  val env: Map<String, String>? = null,
  val providerInstanceId: String? = null,
  val stopOnSettle: Boolean? = null,
  val restartIfNotRunning: Boolean? = null,
)

enum class TerminalStatus { Starting, Running, Exited, Error, Closed }

data class TerminalSummary(
  val key: TerminalKey,
  val cwd: String,
  val worktreePath: String?,
  val status: TerminalStatus,
  val pid: Int?,
  val exitCode: Int?,
  val exitSignal: Int?,
  val label: String,
  val updatedAt: String,
  val hasRunningSubprocess: Boolean?,
)

data class TerminalReplay(
  val summary: TerminalSummary,
  val history: String,
  val historySequenceState: Int?,
  val supportsConditionalWrites: Boolean,
  val sessionGeneration: String?,
  val sequence: Long?,
  val incremental: Boolean,
  val size: TerminalSize?,
  val error: String?,
)

data class TerminalList(val terminals: List<TerminalSummary>, val managerId: String?)

internal sealed interface TerminalEvent {
  class Snapshot(val replay: TerminalReplay) : TerminalEvent
  class Output(val data: String, val sequence: Long?) : TerminalEvent
  class Activity(val label: String, val busy: Boolean, val size: TerminalSize?) : TerminalEvent
  class Cleared(val pending: String?) : TerminalEvent
  class Exited(val code: Int?, val signal: Int?) : TerminalEvent
  class Error(val message: String) : TerminalEvent
  data object Closed : TerminalEvent
}

internal enum class WritePhase(val wire: String) { Start("start"), Continue("continue"), End("end"), Abort("abort") }

internal object TerminalCodec {
  const val MAX_WRITE = 65_536
  const val PASTE_START = "\u001b[200~"
  const val PASTE_END = "\u001b[201~"
  private val envKey = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
  private val provider = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")

  private fun StringBuilder.field(name: String, value: String) {
    append(",\"").append(name).append("\":")
    JsonWriter.quote(this, value)
  }

  private inline fun payload(key: TerminalKey, extra: StringBuilder.() -> Unit) = buildString {
    append("{\"threadId\":")
    JsonWriter.quote(this, key.threadId.value)
    field("terminalId", key.terminalId)
    extra()
    append('}')
  }

  private fun StringBuilder.size(size: TerminalSize) {
    append(",\"cols\":").append(size.cols).append(",\"rows\":").append(size.rows)
  }

  private fun StringBuilder.launch(options: TerminalLaunch) {
    options.cwd?.let {
      require(it.isNotBlank())
      field("cwd", it)
    }
    options.worktreePath?.let {
      require(it.isNotBlank())
      field("worktreePath", it)
    }
    options.size?.let { size(it) }
    options.env?.let { env ->
      require(env.size <= 128 && env.all { envKey.matches(it.key) && it.value.length <= 8192 })
      append(",\"env\":").append(JsonWriter.encodeStringMap(env))
    }
    options.providerInstanceId?.let {
      require(provider.matches(it))
      field("providerInstanceId", it)
    }
    options.stopOnSettle?.let { append(",\"stopOnSettle\":").append(it) }
  }

  fun open(key: TerminalKey, options: TerminalLaunch) = payload(key) {
    requireNotNull(options.cwd)
    launch(options)
  }

  fun subscribe(key: TerminalKey, options: TerminalLaunch?, resume: Boolean, generation: String?, after: Long?) = payload(key) {
    if (options != null) {
      launch(options)
      options.restartIfNotRunning?.let { append(",\"restartIfNotRunning\":").append(it) }
      if (resume) append(",\"resume\":true")
    }
    append(",\"maxHistoryBytes\":524288,\"supportsSnapshotSequenceState\":true")
    if (generation != null && after != null) {
      field("sessionGeneration", generation)
      append(",\"afterSequence\":").append(after)
    }
  }

  fun write(
    key: TerminalKey,
    data: String,
    phase: WritePhase? = null,
    bracketed: Boolean = false,
    pid: Int? = null,
    binary: Boolean = false,
    reply: Boolean = false,
  ) = payload(key) {
    require(data.length <= MAX_WRITE && data.isEmpty() == (!bracketed && phase == WritePhase.Abort))
    field("data", data)
    if (phase != null) field(if (bracketed) "bracketedPaste" else "plainWrite", phase.wire)
    if (pid != null) {
      require(pid > 0)
      append(",\"expectedPid\":").append(pid)
    }
    if (binary) append(",\"binary\":true")
    if (reply) append(",\"reply\":true")
  }

  fun resize(key: TerminalKey, size: TerminalSize) = payload(key) { size(size) }
  fun clear(key: TerminalKey) = payload(key) {}
  fun close(key: TerminalKey, deleteHistory: Boolean) = payload(key) { append(",\"deleteHistory\":").append(deleteHistory) }

  fun stopDevServer(pid: Int, port: Int): String {
    require(pid > 0 && port in 1..65535)
    return "{\"pid\":$pid,\"port\":$port}"
  }

  private fun JsonReader.nullableInt() = if (readNull()) null else readInt()

  private fun size(cols: Int?, rows: Int?) = if (cols != null && rows != null) TerminalSize.clamped(cols, rows) else null

  private object SnapshotKeys : KeyTable("terminal snapshot") {
    val threadId = required("threadId")
    val terminalId = required("terminalId")
    val cwd = required("cwd")
    val worktreePath = required("worktreePath")
    val status = required("status")
    val pid = required("pid")
    val exitCode = required("exitCode")
    val exitSignal = required("exitSignal")
    val label = required("label")
    val updatedAt = required("updatedAt")
    val hasRunningSubprocess = key("hasRunningSubprocess")
    val history = key("history")
    val historySequenceState = key("historySequenceState")
    val supportsConditionalWrites = key("supportsConditionalWrites")
    val sessionGeneration = key("sessionGeneration")
    val sequence = key("sequence")
    val incremental = key("incremental")
    val cols = key("cols")
    val rows = key("rows")
    val error = key("error")
  }

  fun replay(r: JsonReader, metadata: Boolean = false): TerminalReplay {
    var thread: String? = null
    var id: String? = null
    var cwd: String? = null
    var path: String? = null
    var status: TerminalStatus? = null
    var pid: Int? = null
    var exit: Int? = null
    var signal: Int? = null
    var label: String? = null
    var updated: String? = null
    var busy: Boolean? = null
    var history: String? = null
    var state: Int? = null
    var conditional = false
    var generation: String? = null
    var sequence: Long? = null
    var incremental = false
    var cols: Int? = null
    var rows: Int? = null
    var error: String? = null
    r.readMembers(SnapshotKeys) { field ->
      when (field) {
        SnapshotKeys.threadId -> thread = r.readString()
        SnapshotKeys.terminalId -> id = r.readString()
        SnapshotKeys.cwd -> cwd = r.readString()
        SnapshotKeys.worktreePath -> path = r.readStringOrNull()
        SnapshotKeys.status -> status = when (r.readString()) {
          "starting" -> TerminalStatus.Starting
          "running" -> TerminalStatus.Running
          "exited" -> TerminalStatus.Exited
          "error" -> TerminalStatus.Error
          else -> r.fail("unknown terminal status")
        }
        SnapshotKeys.pid -> pid = r.nullableInt()?.also { if (it <= 0) r.fail("invalid terminal pid") }
        SnapshotKeys.exitCode -> exit = r.nullableInt()
        SnapshotKeys.exitSignal -> signal = r.nullableInt()
        SnapshotKeys.label -> label = r.readString()
        SnapshotKeys.updatedAt -> updated = r.readString()
        SnapshotKeys.hasRunningSubprocess -> busy = r.readBoolean()
        SnapshotKeys.history -> history = r.readString()
        SnapshotKeys.historySequenceState -> state = r.readIndex().also {
          if ((it and 7) !in 1..6 || (it > 7 && (it ushr 3) !in 0xd800..0xdbff)) r.fail("invalid history state")
        }
        SnapshotKeys.supportsConditionalWrites -> conditional = r.readBoolean()
        SnapshotKeys.sessionGeneration -> generation = r.readString()
        SnapshotKeys.sequence -> sequence = r.readCount()
        SnapshotKeys.incremental -> incremental = r.readBoolean()
        SnapshotKeys.cols -> cols = r.readInt()
        SnapshotKeys.rows -> rows = r.readInt()
        SnapshotKeys.error -> error = r.readString()
      }
    }
    if (thread == null || id == null || cwd == null || status == null || label == null || updated == null ||
      (if (metadata) busy == null else history == null)) r.fail("incomplete terminal snapshot")
    val summary = TerminalSummary(TerminalKey(ThreadId(thread), id), cwd, path, status, pid, exit, signal, label, updated, busy)
    return TerminalReplay(summary, history.orEmpty(), state, conditional, generation, sequence, incremental, size(cols, rows), error)
  }

  fun metadata(r: JsonReader, previous: TerminalList?): TerminalList {
    var type: String? = null
    var manager: String? = null
    var all: List<TerminalSummary>? = null
    var upsert: TerminalSummary? = null
    var thread: String? = null
    var id: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKeyString() ?: break) {
        "type" -> type = r.readString()
        "managerId" -> manager = r.readString()
        "terminals" -> all = buildList {
          r.beginArray()
          while (r.nextElement()) add(replay(r, metadata = true).summary)
        }
        "terminal" -> upsert = replay(r, metadata = true).summary
        "threadId" -> thread = r.readString()
        "terminalId" -> id = r.readString()
        else -> r.skipValue()
      }
    }
    if (type == "snapshot") return TerminalList(all ?: r.fail("missing terminals"), manager)
    if (previous == null) r.fail("expected terminal metadata snapshot")
    val key = when (type) {
      "remove" -> TerminalKey(ThreadId(thread ?: r.fail("missing thread")), id ?: r.fail("missing terminal"))
      "upsert" -> upsert?.key ?: r.fail("missing summary")
      else -> r.fail("unknown terminal metadata event")
    }
    val remaining = previous.terminals.filterNot { it.key == key }
    return previous.copy(terminals = if (type == "upsert") remaining + checkNotNull(upsert) else remaining)
  }

  private object Keys : KeyTable("terminal") {
    val type = required("type")
    val thread = key("threadId")
    val id = key("terminalId")
    val sequence = key("sequence")
    val snapshot = key("snapshot")
    val data = key("data")
    val exit = key("exitCode")
    val signal = key("exitSignal")
    val message = key("message")
    val pending = key("pendingControlSequence")
    val label = key("label")
    val busy = key("hasRunningSubprocess")
    val cols = key("cols")
    val rows = key("rows")
  }

  fun event(r: JsonReader, key: TerminalKey): TerminalEvent {
    var type: String? = null
    var thread: String? = null
    var id: String? = null
    var sequence: Long? = null
    var snapshot: TerminalReplay? = null
    var data: String? = null
    var exit: Int? = null
    var signal: Int? = null
    var message: String? = null
    var pending: String? = null
    var label: String? = null
    var busy: Boolean? = null
    var cols: Int? = null
    var rows: Int? = null
    r.readMembers(Keys) {
      when (it) {
        Keys.type -> type = r.readString()
        Keys.thread -> thread = r.readString()
        Keys.id -> id = r.readString()
        Keys.sequence -> sequence = r.readCount()
        Keys.snapshot -> snapshot = replay(r)
        Keys.data -> data = r.readString()
        Keys.exit -> exit = r.nullableInt()
        Keys.signal -> signal = r.nullableInt()
        Keys.message -> message = r.readString()
        Keys.pending -> pending = r.readString()
        Keys.label -> label = r.readString()
        Keys.busy -> busy = r.readBoolean()
        Keys.cols -> cols = r.readInt()
        Keys.rows -> rows = r.readInt()
      }
    }
    if (type != "snapshot" && (thread != key.threadId.value || id != key.terminalId)) r.fail("wrong terminal event")
    return when (type) {
      "snapshot", "restarted" -> {
        val replay = snapshot ?: r.fail("missing terminal snapshot")
        if (replay.summary.key != key || (type == "restarted" && replay.incremental)) r.fail("invalid terminal snapshot")
        TerminalEvent.Snapshot(replay)
      }
      "output" -> TerminalEvent.Output(data ?: r.fail("missing output"), sequence)
      "activity" -> TerminalEvent.Activity(label ?: r.fail("missing label"), busy ?: r.fail("missing activity"), size(cols, rows))
      "cleared" -> TerminalEvent.Cleared(pending)
      "exited" -> TerminalEvent.Exited(exit, signal)
      "error" -> TerminalEvent.Error(message ?: r.fail("missing error"))
      "closed" -> TerminalEvent.Closed
      else -> r.fail("unknown terminal event")
    }
  }
}
