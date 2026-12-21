package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.lane.wire.ProjectFile
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers

internal const val PROJECT_FILE = "t3.json"

/**
 * Where a project's t3.json asks new threads to start: true for a new worktree, false for the checkout, null when the file
 * is missing, cut short, unreadable or names neither. T3 Code reads the file leniently, with comments and trailing commas.
 */
internal fun worktreeOf(file: ProjectFile): Boolean? {
  if (file.exists == false || file.truncated) return null
  return try {
    var mode: String? = null
    val reader = JsonReader(lenient(file.contents))
    reader.readMembers(ProjectFileKeys) { key -> if (key == ProjectFileKeys.mode) mode = if (reader.readNull()) null else reader.readString() else reader.skipValue() }
    when (mode) {
      "worktree" -> true
      "local" -> false
      else -> null
    }
  } catch (_: RuntimeException) {
    null
  }
}

private object ProjectFileKeys : KeyTable("T3ProjectFile") {
  val mode = key("defaultThreadEnvMode")
}

private val COMMENTS = Regex("(\"(?:[^\"\\\\]|\\\\.)*\")|//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/")
private val TRAILING_COMMAS = Regex("(\"(?:[^\"\\\\]|\\\\.)*\")|([\\[{]\\s*,)|,(\\s*[}\\]])")

private fun lenient(text: String): String {
  val bare = text.removePrefix("\uFEFF")
  val uncommented = COMMENTS.replace(bare) { match -> if (match.groups[1] != null) match.value else " " }
  return TRAILING_COMMAS.replace(uncommented) { match -> if (match.groups[1] != null || match.groups[2] != null) match.value else match.groups[3]?.value.orEmpty() }
}
