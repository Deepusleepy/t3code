package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault

/** Reads [raw] in one pass. Text that is not exactly one JSON value reads as null, as if it were absent. */
private inline fun <T : Any> readLenient(raw: RawJson?, read: JsonReader.() -> T?): T? {
  val text = raw?.text ?: return null
  return try {
    val reader = JsonReader(text)
    reader.read()?.also { reader.expectEnd() }
  } catch (_: WireFault) {
    null
  } catch (_: IndexOutOfBoundsException) {
    null
  }
}

/** A dynamic tool's input: its top-level strings, and every path it names within [PATH_DEPTH] levels. */
internal class ToolInput(private val strings: Map<String, String>, val paths: List<String>) {
  operator fun get(key: String): String? = strings[key]

  companion object {
    private val PATH_KEYS = setOf("path", "file_path", "filePath", "filename", "file", "paths", "files", "notebook_path", "target_file")
    private const val PATH_DEPTH = 3

    fun read(raw: RawJson?): ToolInput? =
      readLenient(raw) {
        val strings = HashMap<String, String>()
        val paths = ArrayList<String>()
        walk(0, paths, strings)
        ToolInput(strings, paths)
      }

    private fun JsonReader.walk(depth: Int, paths: MutableList<String>, top: MutableMap<String, String>?) {
      when {
        depth > PATH_DEPTH -> skipValue()
        isObject() -> {
          beginObject()
          while (true) {
            val name = nextKeyString() ?: break
            when {
              isString() -> {
                val value = readString()
                top?.put(name, value)
                if (name in PATH_KEYS) paths.addPath(value)
              }
              name in PATH_KEYS && isArray() -> {
                beginArray()
                while (nextElement()) if (isString()) paths.addPath(readString()) else skipValue()
              }
              name !in PATH_KEYS && (isObject() || isArray()) -> walk(depth + 1, paths, null)
              else -> skipValue()
            }
          }
        }
        isArray() -> {
          beginArray()
          while (nextElement()) walk(depth + 1, paths, null)
        }
        else -> skipValue()
      }
    }

    private fun MutableList<String>.addPath(path: String) {
      if (path.isNotBlank() && path !in this) add(path)
    }
  }
}

/** A user-input answer: the request it answers, the question texts it carries, and each answer as text, in the order written. */
internal class AnswerInput(val requestId: String?, val questionTexts: List<String>?, val answers: List<Pair<String, String>>) {
  companion object {
    fun read(raw: RawJson?): AnswerInput? =
      readLenient(raw) {
        objectOrSkip {
          var requestId: String? = null
          var questionTexts: List<String>? = null
          var answers: List<Pair<String, String>> = emptyList()
          beginObject()
          while (true) {
            when (nextKeyString() ?: break) {
              "requestId" -> requestId = stringOrSkip()
              "questionTextById" -> questionTexts = objectOrSkip { members { stringOrSkip() }.mapNotNull { it.second } }
              "answers" -> answers = objectOrSkip { members { answerText() } }.orEmpty()
              else -> skipValue()
            }
          }
          AnswerInput(requestId, questionTexts, answers)
        }
      }

    private inline fun <T> JsonReader.members(value: JsonReader.() -> T): List<Pair<String, T>> {
      val out = ArrayList<Pair<String, T>>()
      beginObject()
      while (true) out.add((nextKeyString() ?: break) to value())
      return out
    }

    private fun JsonReader.answerText(): String {
      if (!isArray()) return scalarText().orEmpty()
      val parts = ArrayList<String>()
      beginArray()
      while (nextElement()) scalarText()?.let(parts::add)
      return parts.joinToString(", ")
    }

    private fun JsonReader.scalarText(): String? {
      if (isString()) return readString()
      if (!isObject() && !isArray()) return readRaw()
      skipValue()
      return null
    }
  }
}

private inline fun <T> JsonReader.objectOrSkip(read: JsonReader.() -> T): T? {
  if (isObject()) return read()
  skipValue()
  return null
}

private fun JsonReader.stringOrSkip(): String? {
  if (isString()) return readString()
  skipValue()
  return null
}
