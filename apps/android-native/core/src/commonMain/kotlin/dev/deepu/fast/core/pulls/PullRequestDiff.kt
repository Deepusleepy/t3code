package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.auth.ORCHESTRATION_PROTOCOL
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.changes.ChangeFile
import dev.deepu.fast.core.changes.Omission
import dev.deepu.fast.core.changes.Patch
import dev.deepu.fast.core.changes.PatchBudget
import dev.deepu.fast.core.domain.DiffFile
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.files.SourceText
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter

fun interface PullRequestDiffTransport {
  suspend fun fetch(request: PullRequestDiffRequest): String
}

data class PullRequestDiffRequest(val ref: PullRequestRef, val cursor: String? = null, val path: String? = null, val accountId: String? = null) {
  fun post(origin: Origin) = HttpRequest(
    method = "POST",
    url = origin.value + "/api/pull-requests/diff",
    headers = listOf(SubscribeWire.PROTOCOL_HEADER to ORCHESTRATION_PROTOCOL.toString()),
    contentType = "application/json",
    body = ref.payload(cursor, path, accountId),
  )
}

internal fun PullRequestRef.payload(cursor: String? = null, path: String? = null, accountId: String? = null): String = buildString {
  require(key.number > 0)
  require(cursor == null || cursor.isNotBlank() && cursor.length <= 4096)
  require(path == null || path.length in 1..4096)
  append("{\"projectId\":")
  JsonWriter.quote(this, projectId.value)
  append(",\"host\":")
  JsonWriter.quote(this, key.host)
  append(",\"repository\":")
  JsonWriter.quote(this, key.repository)
  append(",\"number\":").append(key.number)
  if (accountId != null) {
    append(",\"expectedAccountId\":")
    JsonWriter.quote(this, accountId)
  }
  if (path != null) {
    append(",\"path\":")
    JsonWriter.quote(this, path)
  } else if (cursor != null) {
    append(",\"cursor\":")
    JsonWriter.quote(this, cursor)
  }
  append('}')
}

private fun JsonReader.omittedFile(): DiffFile {
  var path: String? = null
  var plus = 0
  var minus = 0
  fields {
    when (it) {
      "path" -> path = readString()
      "additions" -> plus = readIndex()
      "deletions" -> minus = readIndex()
      else -> skipValue()
    }
  }
  return DiffFile(path ?: fail("missing path"), null, null, plus, minus, null)
}

suspend fun PullRequestCodec.diff(text: String): PullRequestDiff {
  var headSha: String? = null
  var patch: String? = null
  var truncated = false
  var cursor: String? = null
  var omitted = emptyList<DiffFile>()
  var readable = false
  decodePulls(text) {
    fields {
      when (it) {
        "headSha" -> headSha = id()
        "patch" -> patch = readString()
        "truncated" -> truncated = readBoolean()
        "nextCursor" -> cursor = if (readNull()) null else id()
        "omittedFileStats" -> omitted = items(1000) { omittedFile() }
        "withheldFilesReadable" -> readable = readBoolean()
        else -> skipValue()
      }
    }
    if (patch == null) fail("missing patch")
  }
  val budget = PatchBudget()
  val files = mutableListOf<ChangeFile>()
  val stats = omitted.associateBy { it.path }.toMutableMap()
  for (file in budget.parse(patch.orEmpty())) {
    val additions = file.hunks.sumOf { hunk -> hunk.lines.count { it.old == null } }
    val deletions = file.hunks.sumOf { hunk -> hunk.lines.count { it.new == null } }
    val stat = stats.remove(file.path)
    val info = DiffFile(file.path, file.previous, if (file.deleted) "deleted" else null, stat?.additions ?: additions, stat?.deletions ?: deletions, null)
    val patchFile = if (stat == null) file else Patch(file.path, file.previous, file.deleted, emptyList(), SourceText(""), Omission.Truncated, file.index)
    files += ChangeFile(info, patchFile)
  }
  for (info in stats.values) {
    if (!budget.takeFile()) break
    files += ChangeFile(info, Patch(info.path, null, false, emptyList(), SourceText(""), Omission.Truncated, null))
  }
  return PullRequestDiff(files, truncated || budget.truncated || omitted.isNotEmpty(), cursor, readable, omitted.mapTo(mutableSetOf()) { it.path }, headSha)
}
