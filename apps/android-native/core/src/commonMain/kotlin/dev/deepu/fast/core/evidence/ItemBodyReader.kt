package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.wire.JsonWriter

/** One turn item as the host has it now: which it is, whether it is still going, when it last changed, and its body. */
internal class ItemReply(val id: String?, val running: Boolean, val revision: String, val body: ItemBody)

/** Reads one turn item as `orchestration.getTurnItem` returns it. */
internal object ItemBodyReader {
  /** The marker the host appends where it cut a body to fit one reply. */
  const val HOST_CUT_MARKER = "\n… output truncated for transport"

  private const val MAX_BODY_CHARS = 512 * 1024
  private const val MCP_APP_OUTPUT_KEY = "t3McpApp"
  private const val CLAUDE_RAW_BASH_CUTOFF = "2026-10-08T00:00:00"

  private val RUNNING = setOf("idle", "pending", "running", "waiting")

  /** Null when [item] is not one JSON object. */
  fun read(item: String): ItemReply? {
    val tree = JsonTree.parse(item) as? JsonTree.Obj ?: return null
    return ItemReply(tree.string("id"), tree.string("status") in RUNNING, tree.string("updatedAt") ?: tree.string("completedAt") ?: tree.string("startedAt") ?: EvidenceRef.SETTLED, body(tree))
  }

  private fun body(tree: JsonTree.Obj): ItemBody =
    when (tree.string("type")) {
      "command_execution" -> command(tree)
      "file_change" -> fileChange(tree)
      "file_search" -> fileSearch(tree)
      "web_search" -> webSearch(tree)
      "dynamic_tool" -> tool(tree)
      "reasoning" -> reasoning(tree)
      "subagent" -> subagent(tree)
      else -> ItemBody.Empty
    }

  /** What the phone already holds of a tool call: its arguments. */
  fun localInput(args: RawJson): BodySection? = JsonTree.parse(args.text)?.let(::input)

  private fun command(item: JsonTree.Obj): ItemBody {
    val raw = item.string("output")?.let { unwrapClaudeBash(item, it) } ?: return ItemBody.Empty
    val (text, cut) = cutOf(raw)
    if (text.isBlank()) return ItemBody.Empty
    if (TerminalText.isPlain(text)) return output(text, cut)
    val terminal = TerminalText(MAX_BODY_CHARS).also { it.append(text) }
    return output(terminal.text(), if (cut == Cut.None && terminal.dropped) Cut.Earlier else cut)
  }

  private fun output(text: String, cut: Cut) = if (text.isBlank()) ItemBody.Empty else ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(text), cut)))

  private fun unwrapClaudeBash(item: JsonTree.Obj, output: String): String {
    if (!output.trimStart().startsWith("{\"stdout\"")) return output
    val driver = ((item["nativeItemRef"] as? JsonTree.Obj)?.string("driver"))
    val started = item.string("startedAt") ?: item.string("updatedAt") ?: return output
    if (driver != "claudeAgent" || started >= CLAUDE_RAW_BASH_CUTOFF) return output
    val envelope = JsonTree.parse(output) as? JsonTree.Obj ?: return output
    val stdout = envelope.string("stdout") ?: return output
    val stderr = envelope.string("stderr") ?: return output
    val interrupted = (envelope["interrupted"] as? JsonTree.Literal)?.text
    if (interrupted != "true" && interrupted != "false") return output
    val out = if (stdout.isNotBlank()) stdout else ""
    val err = if (stderr.isNotBlank()) stderr else ""
    return if (out.isNotEmpty() && err.isNotEmpty() && !out.endsWith("\n")) "$out\n$err" else out + err
  }

  private fun fileChange(item: JsonTree.Obj): ItemBody {
    val diff = item.string("diffStr")
    if (diff != null && diff.isNotBlank()) {
      val (text, cut) = cutOf(diff)
      val failed = item.string("status") == "failed"
      if (failed && !looksLikePatch(text)) return ItemBody(listOf(BodySection(SectionKind.Error, TextLines.of(text.trim()), cut)))
      return ItemBody(listOf(BodySection(SectionKind.Patch, TextLines.of(text, ::patchTone), cut)))
    }
    val old = item.string("oldStr")
    val new = item.string("newStr")
    if (old == null && new == null) return ItemBody.Empty
    var cut = Cut.None
    val lines = LineBuilder()
    old?.let { cutOf(it) }?.let { (text, oldCut) ->
      if (oldCut != Cut.None) cut = oldCut
      if (text.isNotEmpty()) text.trimEnd('\n').split('\n').forEach { lines.add("-$it", LineTone.Removed) }
    }
    new?.let { cutOf(it) }?.let { (text, newCut) ->
      if (newCut != Cut.None) cut = newCut
      if (text.isNotEmpty()) text.trimEnd('\n').split('\n').forEach { lines.add("+$it", LineTone.Added) }
    }
    return ItemBody(listOf(BodySection(SectionKind.Patch, lines.build(), cut)))
  }

  private fun looksLikePatch(text: String): Boolean = text.startsWith("@@") || text.startsWith("---") || text.startsWith("diff ") || text.contains("\n@@") || text.contains("\n+++ ")

  internal fun patchTone(text: String, start: Int, end: Int): LineTone {
    if (start >= end) return LineTone.Plain
    return when (text[start]) {
      '+' -> if (text.startsWith("+++ ", start)) LineTone.Heading else LineTone.Added
      '-' -> if (text.startsWith("--- ", start)) LineTone.Heading else LineTone.Removed
      '@' -> if (text.startsWith("@@", start)) LineTone.Hunk else LineTone.Plain
      'd' -> if (text.startsWith("diff ", start)) LineTone.Heading else LineTone.Plain
      'i' -> if (text.startsWith("index ", start)) LineTone.Muted else LineTone.Plain
      '\\' -> LineTone.Muted
      else -> LineTone.Plain
    }
  }

  private fun fileSearch(item: JsonTree.Obj): ItemBody {
    val results = (item["results"] as? JsonTree.Arr)?.items?.filterIsInstance<JsonTree.Obj>().orEmpty()
    failure(item, results)?.let { return ItemBody(listOf(BodySection(SectionKind.Error, TextLines.of(it)))) }
    if (results.isEmpty()) return ItemBody.Empty
    val groups = LinkedHashMap<String, MutableList<JsonTree.Obj>>()
    for (result in results) groups.getOrPut(result.string("fileName").orEmpty()) { ArrayList() }.add(result)
    val lines = LineBuilder()
    val plainList = groups.values.all { group -> group.all { lineOf(it) == null && it.string("preview").isNullOrBlank() } }
    for ((fileName, group) in groups) {
      if (!plainList && lines.count > 0) lines.add("", LineTone.Plain)
      lines.add(fileName, if (plainList) LineTone.Plain else LineTone.Heading)
      if (plainList) continue
      for (result in group) {
        val preview = result.string("preview")?.trimEnd().orEmpty()
        val line = lineOf(result)
        if (line == null) {
          if (preview.isNotBlank()) lines.add(preview, LineTone.Plain)
          continue
        }
        val column = (result["column"] as? JsonTree.Literal)?.text?.takeIf { it != "null" }
        val position = if (column == null) line else "$line:$column"
        lines.add("$position: $preview".trimEnd(), LineTone.Plain)
      }
    }
    return ItemBody(listOf(BodySection(SectionKind.Results, lines.build())))
  }

  private fun lineOf(result: JsonTree.Obj): String? = (result["line"] as? JsonTree.Literal)?.text?.takeIf { it != "null" }

  private fun failure(item: JsonTree.Obj, results: List<JsonTree.Obj>): String? {
    if (item.string("status") != "failed" || results.size != 1) return null
    val result = results[0]
    if (lineOf(result) != null || (result["column"] as? JsonTree.Literal)?.text?.takeIf { it != "null" } != null) return null
    val preview = result.string("preview")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val error = if (preview.startsWith("{")) JsonTree.parse(preview) as? JsonTree.Obj else null
    val message = error?.takeIf { it.members.size == 1 }?.string("message")?.trim()
    return if (!message.isNullOrEmpty()) message else preview
  }

  private fun webSearch(item: JsonTree.Obj): ItemBody {
    val results = (item["results"] as? JsonTree.Arr)?.items?.filterIsInstance<JsonTree.Obj>().orEmpty()
    if (results.isEmpty()) return ItemBody.Empty
    val lines = LineBuilder()
    for (result in results) {
      val url = result.string("url").orEmpty()
      val title = result.string("title")?.trim()?.takeIf { it.isNotEmpty() }
      if (lines.count > 0) lines.add("", LineTone.Plain)
      lines.add(title ?: url, LineTone.Heading)
      if (title != null && url.isNotEmpty()) lines.add(url, LineTone.Muted)
      result.string("snippet")?.trim()?.takeIf { it.isNotEmpty() }?.split('\n')?.forEach { lines.add(it, LineTone.Plain) }
    }
    return ItemBody(listOf(BodySection(SectionKind.Results, lines.build())))
  }

  private fun tool(item: JsonTree.Obj): ItemBody {
    val sections = ArrayList<BodySection>(2)
    item["input"]?.let(::input)?.let(sections::add)
    val viewed = item.string("viewedImagePath")?.takeIf { it.isNotBlank() }
    val output = item["output"]?.let(::appResult)?.let { formatToolValue(it, false) } ?: item["output"]?.let { formatToolValue(it, viewed != null) }
    if (output != null) {
      val (text, cut) = cutInside(output)
      if (text.isNotBlank()) sections += BodySection(SectionKind.Output, TextLines.of(text), cut)
    }
    return ItemBody(sections, viewed)
  }

  private fun reasoning(item: JsonTree.Obj): ItemBody {
    val raw = item.string("text") ?: return ItemBody.Empty
    val (text, cut) = cutOf(raw)
    return output(text, cut)
  }

  private fun subagent(item: JsonTree.Obj): ItemBody {
    val sections = ArrayList<BodySection>(2)
    item.string("prompt")?.takeIf { it.isNotBlank() }?.let { raw ->
      val (text, cut) = cutOf(raw)
      if (text.isNotBlank()) sections += BodySection(SectionKind.Input, TextLines.of(text), cut)
    }
    val out = item.string("result") ?: item.string("progress")
    if (!out.isNullOrBlank()) {
      val (text, cut) = cutOf(out)
      if (text.isNotBlank()) sections += BodySection(SectionKind.Output, TextLines.of(text), cut)
    }
    return ItemBody(sections)
  }

  private fun appResult(output: JsonTree): JsonTree? {
    if (output !is JsonTree.Obj || output[MCP_APP_OUTPUT_KEY] == null) return null
    val result = output["result"] ?: return null
    if (result !is JsonTree.Obj) return result
    val structured = result["structuredContent"]?.takeUnless { it is JsonTree.Literal || it.isBlankValue() }
    val content = result["content"]
    val images = (content as? JsonTree.Arr)?.items?.any { (it as? JsonTree.Obj)?.string("type") == "image" } == true
    if (structured != null && content != null && images) return JsonTree.Obj(listOf("content" to content, "structuredContent" to structured))
    return structured ?: content ?: JsonTree.Null
  }

  private fun input(args: JsonTree): BodySection? {
    if (args is JsonTree.Obj && args.isSummarized()) {
      val summary = args.string("summary").orEmpty()
      return BodySection(SectionKind.Input, TextLines.of(summary), Cut.Host)
    }
    if (args is JsonTree.Obj) {
      if (args.members.isEmpty()) return null
      val lines = LineBuilder()
      for ((key, value) in args.members) {
        val text = if (value is JsonTree.Str && value.value.isNotEmpty()) value.value else value.compact()
        val rows = text.split('\n')
        if (rows.size == 1) {
          lines.add("$key: $text", LineTone.Plain)
        } else {
          lines.add("$key:", LineTone.Muted)
          rows.forEach { lines.add(it, LineTone.Plain) }
        }
      }
      return BodySection(SectionKind.Input, lines.build())
    }
    val (text, cut) = cutInside(formatToolValue(args, false) ?: return null)
    return BodySection(SectionKind.Input, TextLines.of(text), cut)
  }

  private fun JsonTree.Obj.isSummarized(): Boolean = (get("truncated") as? JsonTree.Literal)?.text == "true" && get("summary") is JsonTree.Str

  private fun cutOf(text: String): Pair<String, Cut> =
    if (text.endsWith(HOST_CUT_MARKER)) text.substring(0, text.length - HOST_CUT_MARKER.length) to Cut.Host else text to Cut.None

  /** A tool's blocks are joined after the host cut one of them, so the marker may stand at the end of any line. */
  private fun cutInside(text: String): Pair<String, Cut> {
    var at = text.indexOf(HOST_CUT_MARKER)
    if (at < 0) return text to Cut.None
    val out = StringBuilder(text.length)
    var from = 0
    while (at >= 0) {
      val end = at + HOST_CUT_MARKER.length
      out.append(text, from, if (end == text.length || text[end] == '\n') at else end)
      from = end
      at = text.indexOf(HOST_CUT_MARKER, end)
    }
    out.append(text, from, text.length)
    return if (out.length == text.length) text to Cut.None else out.toString() to Cut.Host
  }

  private const val MAX_BLOCK_DEPTH = 4

  internal fun formatToolValue(value: JsonTree, hasImagePreview: Boolean): String? {
    if (value === JsonTree.Null || (value is JsonTree.Literal && value.text == "null")) return null
    if (hasImagePreview && value is JsonTree.Obj) {
      if (value.string("type") == "image") return null
      val structured = value["structuredContent"] as? JsonTree.Obj
      if (structured?.string("type") == "image") return value["content"]?.let { formatToolValue(it, true) }
    }
    val text = textFromBlocks(value, 0, hasImagePreview)
    if (text != null) return if (text.isNotBlank()) prettyJsonText(text) else null
    return formatJson(value)
  }

  private fun formatJson(value: JsonTree): String? {
    if (value.isBlankValue()) return null
    return laidOutUnlessFarLonger(value)
  }

  private fun textFromBlocks(value: JsonTree, depth: Int, imagesPreviewed: Boolean): String? {
    if (depth > MAX_BLOCK_DEPTH) return null
    return when (value) {
      is JsonTree.Str -> value.value
      is JsonTree.Arr -> {
        val parts = value.items.map { textFromBlocks(it, depth + 1, imagesPreviewed) ?: return null }
        parts.filter { it.isNotEmpty() }.joinToString("\n")
      }
      is JsonTree.Literal -> null
      is JsonTree.Obj -> objectText(value, depth, imagesPreviewed)
    }
  }

  private fun objectText(value: JsonTree.Obj, depth: Int, imagesPreviewed: Boolean): String? {
    val type = value.string("type")
    if (type == "text") value.string("text")?.let { return it }
    if (type == "content") (value["content"] as? JsonTree.Obj)?.let { return textFromBlocks(it, depth + 1, imagesPreviewed) }
    if (type == "image") return if (imagesPreviewed) "" else "[image]"
    if (type == "resource_link") value.string("uri")?.let { return it }
    if (type == "resource") {
      (value["resource"] as? JsonTree.Obj)?.let { resource ->
        resource.string("text")?.let { return it }
        resource.string("uri")?.let { return it }
      }
    }
    val keys = value.members.map { it.first }.filter { it != "isError" && it != "is_error" && it != "_meta" }
    val content = value["content"]
    if (keys.size == 1 && keys[0] == "content" && content != null) return textFromBlocks(content, depth + 1, imagesPreviewed)
    if (keys.size == 2 && "content" in keys && "structuredContent" in keys && content != null) {
      val text = textFromBlocks(content, depth + 1, imagesPreviewed)
      val images = (content as? JsonTree.Arr)?.items?.filter { (it as? JsonTree.Obj)?.string("type") == "image" }.orEmpty()
      val structured = value["structuredContent"]?.let(::formatJson)
      if (structured != null && (images.isNotEmpty() || text.isNullOrBlank())) {
        val markers = textFromBlocks(JsonTree.Arr(images), depth + 1, imagesPreviewed)
        return listOfNotNull(structured, markers?.takeIf { it.isNotEmpty() }).joinToString("\n")
      }
      return text
    }
    return null
  }

  internal fun prettyJsonText(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || (trimmed[0] != '{' && trimmed[0] != '[')) return text
    JsonTree.parse(trimmed)?.let { return it.pretty(MAX_BODY_CHARS) ?: text }
    val out = StringBuilder()
    for (line in trimmed.splitToSequence('\n')) {
      if (line.isBlank()) continue
      val document = JsonTree.parse(line.trim()) ?: return text
      if (out.isNotEmpty()) out.append("\n\n")
      out.append(document.pretty(MAX_BODY_CHARS - out.length) ?: return text)
    }
    return out.toString()
  }

  private fun laidOutUnlessFarLonger(value: JsonTree): String = value.pretty(MAX_BODY_CHARS) ?: value.compact()

  private fun JsonTree.compact(): String = StringBuilder().also { writeCompact(it) }.toString()

  private fun JsonTree.writeCompact(out: StringBuilder) {
    when (this) {
      is JsonTree.Str -> JsonWriter.quote(out, value)
      is JsonTree.Literal -> out.append(text)
      is JsonTree.Arr -> {
        out.append('[')
        items.forEachIndexed { index, item ->
          if (index > 0) out.append(',')
          item.writeCompact(out)
        }
        out.append(']')
      }
      is JsonTree.Obj -> {
        out.append('{')
        members.forEachIndexed { index, (key, item) ->
          if (index > 0) out.append(',')
          JsonWriter.quote(out, key)
          out.append(':')
          item.writeCompact(out)
        }
        out.append('}')
      }
    }
  }
}

internal class LineBuilder {
  private val text = StringBuilder()
  private val tones = ArrayList<LineTone>()

  val count: Int
    get() = tones.size

  fun add(line: String, tone: LineTone) {
    var start = 0
    while (true) {
      val newline = line.indexOf('\n', start)
      if (tones.isNotEmpty()) text.append('\n')
      text.append(line, start, if (newline < 0) line.length else newline)
      tones += tone
      if (newline < 0) return
      start = newline + 1
    }
  }

  fun build(): TextLines {
    var index = 0
    return TextLines.of(text.toString()) { _, _, _ -> tones[index++] }
  }
}
