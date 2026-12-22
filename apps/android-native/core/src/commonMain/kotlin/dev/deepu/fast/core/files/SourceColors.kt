package dev.deepu.fast.core.files

import dev.deepu.fast.core.markdown.CodeHighlighter
import dev.deepu.fast.core.markdown.CodeToken
import dev.deepu.fast.core.markdown.SpanSink
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The colored runs of a file, in order and never overlapping, known up to [coveredTo]. Two ints a run instead of an object. */
class SourceColors private constructor(private val packed: IntArray, private val ends: IntArray, val count: Int, val coveredTo: Int) {
  fun start(index: Int): Int = packed[index] ushr TOKEN_BITS

  fun end(index: Int): Int = ends[index]

  fun token(index: Int): CodeToken = TOKENS[packed[index] and TOKEN_MASK]

  /** The first run that ends after [offset], or [count]. */
  fun firstAfter(offset: Int): Int {
    var low = 0
    var high = count
    while (low < high) {
      val middle = (low + high) ushr 1
      if (ends[middle] > offset) high = middle else low = middle + 1
    }
    return low
  }

  /** Colors as they are found. What was published before keeps its own count, so it never sees a run added later. */
  private class Collector(private val job: Job?, private val progress: (SourceColors) -> Unit) : SpanSink {
    private var packed = IntArray(FIRST_RUNS)
    private var ends = IntArray(FIRST_RUNS)
    private var count = 0
    private var publishAt = FIRST_CHARS

    override fun add(start: Int, end: Int, token: CodeToken) {
      if (start >= publishAt) {
        publish(start)
        publishAt = start * 2
      }
      if (count % CHECK_EVERY == 0) job?.ensureActive()
      if (count == packed.size) {
        packed = packed.copyOf(count * 2)
        ends = ends.copyOf(count * 2)
      }
      packed[count] = (start shl TOKEN_BITS) or token.ordinal
      ends[count++] = end
    }

    fun publish(coveredTo: Int) = progress(SourceColors(packed, ends, count, coveredTo))
  }

  companion object {
    val NONE = SourceColors(IntArray(0), IntArray(0), 0, 0)
    private const val TOKEN_BITS = 3
    private const val TOKEN_MASK = 7
    private val TOKENS = CodeToken.entries.toTypedArray()
    private const val FIRST_RUNS = 1024

    /** Covers the first screen of any file, so its colors do not wait for the rest. */
    private const val FIRST_CHARS = 8 * 1024
    private const val CHECK_EVERY = 1024

    /** Colors all of [text], handing what is known so far to [progress]: the first screens at once, then each time twice as much is done. */
    suspend fun scan(path: String, text: String, progress: (SourceColors) -> Unit) {
      val collector = Collector(currentCoroutineContext()[Job], progress)
      languageOf(path)?.let { CodeHighlighter.scan(it, text, collector) }
      collector.publish(text.length)
    }
  }
}

private val NAMED_LANGUAGES =
  mapOf(
    "dockerfile" to "sh", "containerfile" to "sh", "makefile" to "sh", "justfile" to "sh", ".bashrc" to "sh", ".zshrc" to "sh", ".profile" to "sh",
    "gemfile" to "rb", "rakefile" to "rb", "podfile" to "rb", "fastfile" to "rb", ".prettierrc" to "json", ".gitignore" to "sh", ".editorconfig" to "ini",
  )

private val EXTENSION_LANGUAGES =
  mapOf(
    "htm" to "html", "xhtml" to "html", "astro" to "html", "plist" to "xml", "xib" to "xml", "storyboard" to "xml", "csproj" to "xml",
    "pyi" to "py", "m" to "objc", "mm" to "cpp", "hxx" to "cpp", "properties" to "ini", "conf" to "ini", "cfg" to "ini", "command" to "sh",
    "sass" to "scss", "webmanifest" to "json", "map" to "json",
  )

/** The highlighter's name for what [path] holds, or null when it has no colors for it. */
fun languageOf(path: String): String? {
  val name = path.substring(path.lastIndexOf('/') + 1).lowercase()
  NAMED_LANGUAGES[name]?.let { return it }
  val extension = name.substringAfterLast('.', "")
  val language = EXTENSION_LANGUAGES[extension] ?: extension
  return language.takeIf(CodeHighlighter::supports)
}
