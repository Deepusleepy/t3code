package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

internal object HandoffCodec {
  private fun writeThread(thread: ThreadId, out: StringBuilder) {
    out.append("{\"threadId\":")
    quote(out, thread.value)
    out.append('}')
  }

  val adopt = Rpc("threadHandoff.adopt", ::writeThread) { reader -> reader.fields { reader.skipValue() } }

  val options = Rpc("threadHandoff.options", ::writeThread) { reader ->
    var scratch = false
    var options: List<HandoffOption>? = null
    reader.fields {
      when (it) {
        "scratch" -> scratch = reader.readBoolean()
        "options" -> options = reader.list { option() }
        else -> reader.skipValue()
      }
    }
    val targets = options ?: reader.fail("Missing options")
    if (scratch) targets.map { it.copy(scratch = true) } else targets
  }

  val start = Rpc<StartMove, Transfer>("threadHandoff.start", { move, out ->
    out.append("{\"threadId\":")
    quote(out, move.threadId.value)
    out.append(",\"environmentId\":")
    quote(out, move.environmentId.value)
    move.projectId?.let {
      out.append(",\"projectId\":")
      quote(out, it.value)
    }
    move.requestId?.let {
      out.append(",\"turnItemId\":")
      quote(out, it)
    }
    out.append('}')
  }) { it.transfer() }

  val cancel = Rpc<CancelMove, Unit>("threadHandoff.cancel", { move, out ->
    out.append("{\"threadId\":")
    quote(out, move.threadId.value)
    out.append(",\"handoffId\":")
    quote(out, move.handoffId)
    out.append('}')
  }) { reader -> reader.fields { reader.skipValue() } }

  val request = Rpc<MoveRequest, RequestStatus?>("orchestration.getTurnItem", { request, out ->
    out.append("{\"threadId\":")
    quote(out, request.threadId.value)
    out.append(",\"itemId\":")
    quote(out, request.itemId)
    out.append('}')
  }) { reader ->
    var thread: String? = null
    var item: String? = null
    var pending: Boolean? = null
    var request = false
    reader.fields { key ->
      if (key != "item") reader.skipValue()
      else if (!reader.readNull()) reader.fields {
        when (it) {
          "type" -> request = reader.readString() == "handoff_request"
          "handoffStatus" -> pending = when (reader.readString()) {
            "pending" -> true
            "accepted", "declined", "cancelled" -> false
            else -> reader.fail("Unknown handoff status")
          }
          "threadId" -> thread = reader.id()
          "id" -> item = reader.id()
          else -> reader.skipValue()
        }
      }
    }
    if (!request) null else RequestStatus(
      MoveRequest(ThreadId(thread ?: reader.fail("Missing thread")), item ?: reader.fail("Missing item")),
      pending ?: reader.fail("Missing handoff status"),
    )
  }

  val status = Rpc<ThreadId, SourceThread>("orchestration.getThreadProjection", { thread, out ->
    out.append("{\"threadId\":")
    quote(out, thread.value)
    out.append(",\"fields\":[]}")
  }) { reader ->
    var thread: SourceThread? = null
    reader.fields { if (it == "thread") thread = reader.source() else reader.skipValue() }
    thread ?: reader.fail("Missing thread")
  }

  private inline fun JsonReader.fields(read: (String) -> Unit) {
    beginObject()
    while (true) read(nextKeyString() ?: break)
  }

  private inline fun <T> JsonReader.list(read: JsonReader.() -> T) = buildList {
    beginArray()
    while (nextElement()) add(read())
  }

  private fun JsonReader.id() = readString().takeIf { it.isNotBlank() && it == it.trim() } ?: fail("Invalid ID")

  private fun JsonReader.option(): HandoffOption {
    var environment: EnvironmentId? = null
    var label: String? = null
    var project: ProjectId? = null
    var reason: String? = null
    var hasReason = false
    var hasProject = false
    var selection = false
    var choices = emptyList<HandoffFolder>()
    fields {
      when (it) {
        "environmentId" -> environment = EnvironmentId(id())
        "label" -> label = readString()
        "projectId" -> {
          project = if (readNull()) null else ProjectId(id())
          hasProject = true
        }
        "reason" -> {
          reason = readStringOrNull()
          hasReason = true
        }
        "projectSelectionRequired" -> selection = readBoolean()
        "projectChoices" -> choices = list { folder() }
        else -> skipValue()
      }
    }
    if (!hasReason || !hasProject) fail("Missing link eligibility")
    val target = environment ?: fail("Missing environmentId")
    return HandoffOption(target, label?.ifBlank { target.value } ?: fail("Missing label"), project, reason, selection, choices)
  }

  private fun JsonReader.folder(): HandoffFolder {
    var project: ProjectId? = null
    var title: String? = null
    var path: String? = null
    fields {
      when (it) {
        "id" -> project = ProjectId(id())
        "title" -> title = readString()
        "workspaceRoot" -> path = readString()
        else -> skipValue()
      }
    }
    return HandoffFolder(project ?: fail("Missing id"), title ?: fail("Missing title"), path ?: fail("Missing workspaceRoot"), fromPeer = true)
  }

  private fun JsonReader.source(): SourceThread {
    var thread: ThreadId? = null
    var move: Transfer? = null
    var fenced = false
    fields { key ->
      when (key) {
        "id" -> thread = ThreadId(id())
        "handoff" -> move = if (readNull()) null else transfer()
        "linkOrigin" -> if (!readNull()) {
          var adopted = false
          var full = false
          fields {
            when (it) {
              "access" -> full = readString() == "full-access"
              "adopted" -> adopted = readBoolean()
              else -> skipValue()
            }
          }
          fenced = !adopted && !full
        }
        else -> skipValue()
      }
    }
    return SourceThread(thread ?: fail("Missing thread ID"), move, fenced)
  }

  private fun JsonReader.transfer(): Transfer {
    var state: String? = null
    var move: String? = null
    var environment: EnvironmentId? = null
    var label: String? = null
    var thread: ThreadId? = null
    var error: String? = null
    var confirming = false
    fields {
      when (it) {
        "state" -> state = readString()
        "handoffId" -> move = id()
        "environmentId" -> environment = EnvironmentId(id())
        "label" -> label = readString()
        "threadId" -> thread = ThreadId(id())
        "lastError" -> error = readString()
        "confirmingImport" -> confirming = readBoolean()
        else -> skipValue()
      }
    }
    val target = environment ?: fail("Missing environmentId")
    val name = label?.ifBlank { target.value } ?: fail("Missing label")
    val moveId = move ?: fail("Missing handoffId")
    val progress = when (state) {
      "pending" -> HandoffState.Pending(moveId, name)
      "departing" -> HandoffState.Departing(moveId, name, confirming)
      "departed" -> HandoffState.Moved(moveId, name, ThreadRef(target, thread ?: fail("Missing destination thread")))
      "failed" -> HandoffState.Failed(error ?: fail("Missing lastError"), moveId)
      else -> fail("Unknown handoff state")
    }
    return Transfer(target, progress)
  }
}
