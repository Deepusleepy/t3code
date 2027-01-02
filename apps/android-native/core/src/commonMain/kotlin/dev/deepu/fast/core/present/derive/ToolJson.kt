package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault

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

private object ToolKeys : KeyTable("ToolInput") {
  val path = key("path")
  val filePathSnake = key("file_path")
  val filePath = key("filePath")
  val filename = key("filename")
  val file = key("file")
  val paths = key("paths")
  val files = key("files")
  val notebookPath = key("notebook_path")
  val targetFile = key("target_file")
  val kind = key("kind")
  val pattern = key("pattern")
  val query = key("query")
  val searchTerm = key("searchTerm")
  val regex = key("regex")
  val grep = key("grep")
  val needle = key("needle")
  val glob = key("glob")
  val globPattern = key("globPattern")
  val include = key("include")
  val filePattern = key("filePattern")
  val directory = key("directory")
  val dir = key("dir")
  val cwd = key("cwd")
  val root = key("root")

  fun isPath(id: Int): Boolean = id in path..targetFile

  fun isTopString(id: Int): Boolean = id == path || id in kind..root
}

internal class ToolInput(private val strings: Map<String, String>, val paths: List<String>) {
  operator fun get(key: String): String? = strings[key]

  companion object {
    private const val PATH_DEPTH = 3

    fun read(raw: RawJson?): ToolInput? =
      readLenient(raw) {
        var strings: HashMap<String, String>? = null
        var paths: ArrayList<String>? = null
        fun putTop(key: String, value: String) {
          val map = strings ?: HashMap<String, String>(4).also { strings = it }
          map[key] = value
        }
        fun addPath(value: String) {
          if (value.isBlank()) return
          val list = paths ?: ArrayList<String>(4).also { paths = it }
          if (value !in list) list.add(value)
        }
        fun JsonReader.walk(depth: Int, topLevel: Boolean) {
          when {
            depth > PATH_DEPTH -> skipValue()
            isObject() -> {
              beginObject()
              while (true) {
                val id = nextKey(ToolKeys)
                if (id == JsonReader.END) break
                val isPathKey = id >= 0 && ToolKeys.isPath(id)
                when {
                  isString() -> {
                    val wantTop = topLevel && id >= 0 && ToolKeys.isTopString(id)
                    if (wantTop || isPathKey) {
                      val value = readString()
                      if (wantTop) putTop(ToolKeys.nameOf(id), value)
                      if (isPathKey) addPath(value)
                    } else {
                      skipValue()
                    }
                  }
                  isPathKey && isArray() -> {
                    beginArray()
                    while (nextElement()) if (isString()) addPath(readString()) else skipValue()
                  }
                  !isPathKey && (isObject() || isArray()) -> walk(depth + 1, false)
                  else -> skipValue()
                }
              }
            }
            isArray() -> {
              beginArray()
              while (nextElement()) walk(depth + 1, false)
            }
            else -> skipValue()
          }
        }
        walk(0, true)
        ToolInput(strings ?: emptyMap(), paths ?: emptyList())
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
