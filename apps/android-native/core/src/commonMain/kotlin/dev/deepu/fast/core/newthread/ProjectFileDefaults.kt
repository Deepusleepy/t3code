package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.lane.wire.ProjectFile
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers

internal const val PROJECT_FILE = "t3.json"

internal enum class FileAnswer { Reading, Local, Worktree, Failed }

/**
 * Where a project's t3.json asks new threads to start. A missing file, or one without the setting, means the checkout; one cut
 * short or unreadable is no answer and [FileAnswer.Failed]. T3 Code reads the file leniently, with comments and trailing commas.
 */
internal fun workspaceAskedBy(file: ProjectFile): FileAnswer {
  if (file.exists == false) return FileAnswer.Local
  if (file.truncated) return FileAnswer.Failed
  return try {
    var mode: String? = null
    val text = lenient(file.contents)
    JsonReader(text).checkDocument()
    val reader = JsonReader(text)
    reader.readMembers(ProjectFileKeys) { key -> if (key == ProjectFileKeys.mode) mode = if (reader.readNull()) null else reader.readString() else reader.skipValue() }
    when (mode) {
      "worktree" -> FileAnswer.Worktree
      "local", null -> FileAnswer.Local
      else -> FileAnswer.Failed
    }
  } catch (_: RuntimeException) {
    FileAnswer.Failed
  }
}

private object ProjectFileKeys : KeyTable("T3ProjectFile") {
  val mode = key("defaultThreadEnvMode")
}

private const val DEEPEST = 256
private val NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

private fun JsonReader.checkDocument() {
  checkValue(0)
  expectEnd()
}

private fun JsonReader.checkValue(depth: Int) {
  if (depth > DEEPEST) fail("nested too deeply")
  when {
    isObject() -> {
      beginObject()
      while (nextKeyString() != null) checkValue(depth + 1)
    }
    isArray() -> {
      beginArray()
      while (nextElement()) checkValue(depth + 1)
    }
    isString() -> readString()
    isBoolean() -> readBoolean()
    isNumber() -> if (!NUMBER.matches(readRaw())) fail("malformed number")
    !readNull() -> fail("expected value")
  }
}

private val COMMENTS = Regex("(\"(?:[^\"\\\\]|\\\\.)*\")|//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/")
private val TRAILING_COMMAS = Regex("(\"(?:[^\"\\\\]|\\\\.)*\")|([\\[{]\\s*,)|,(\\s*[}\\]])")

private fun lenient(text: String): String {
  val bare = text.removePrefix("\uFEFF")
  val uncommented = COMMENTS.replace(bare) { match -> match.groups[1]?.value?.also { string -> require(string.none { it < ' ' }) { "raw control character in a string" } } ?: " " }
  return TRAILING_COMMAS.replace(uncommented) { match -> if (match.groups[1] != null || match.groups[2] != null) match.value else match.groups[3]?.value.orEmpty() }
}
