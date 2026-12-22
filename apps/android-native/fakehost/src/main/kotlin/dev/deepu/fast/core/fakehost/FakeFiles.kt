package dev.deepu.fast.core.fakehost

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.TreeMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The host's disk as upstream's file methods show it: `projects.listEntries` one folder at a time and unsorted,
 * `projects.searchEntries` best match first and never inside ignored folders, `projects.readFile` cut at 1 MB with its typed
 * failures, and `assets.createUrl` for a file the host streams whole. As there, only a relative path that a link leads out of the
 * workspace is flagged `readOnly`; an absolute one is read in place and not flagged. Paths here are absolute.
 */
class FakeFiles internal constructor(private val lock: Any, private val attachments: FakeAttachments) {
  private class Node(var bytes: ByteArray, var revision: Int)

  private val nodes = TreeMap<String, Node>()
  private val roots = HashSet<String>()
  private val ignored = HashSet<String>()
  private val forbidden = HashSet<String>()
  private val links = HashMap<String, String>()
  private var revisions = 0

  /** Whether the host answers the file methods at all. */
  @Volatile var enabled = true

  fun root(path: String) = synchronized(lock) { roots += path }

  fun write(path: String, text: String) = write(path, text.encodeToByteArray())

  fun write(path: String, bytes: ByteArray) {
    synchronized(lock) { nodes[path] = Node(bytes, ++revisions) }
  }

  /** Deletes the file or folder at [path]. */
  fun delete(path: String) {
    synchronized(lock) {
      nodes.keys.removeAll { it == path || it.startsWith("$path/") }
      roots -= path
    }
  }

  fun ignore(path: String) = synchronized(lock) { ignored += path }

  /** The host's own user may not read [path]. */
  fun forbid(path: String) = synchronized(lock) { forbidden += path }

  /** Makes [path] a symbolic link to [target]. */
  fun link(path: String, target: String) = synchronized(lock) { links[path] = target }

  internal fun register(host: FakeHost) {
    host.onCall(LIST) { answer(it, ::list) }
    host.onCall(SEARCH) { answer(it, ::search) }
    host.onCall(READ) { answer(it, ::read) }
    attachments.hostFile = ::asset
  }

  private fun answer(request: ClientRequest, work: (JsonObject) -> Reply): Reply =
    if (enabled) synchronized(lock) { work(request.payload) } else Reply.Die("Unknown request tag: ${request.tag}")

  private fun rootExists(cwd: String) = cwd in roots || nodes.keys.any { it.startsWith("$cwd/") }

  private fun isIgnored(path: String) = ignored.any { path == it || path.startsWith("$it/") }

  private fun list(input: JsonObject): Reply {
    val cwd = input.string("cwd")!!.trimEnd('/')
    if (!rootExists(cwd)) return fail("ProjectListEntriesError", "Failed to list workspace entries in '$cwd'.", "cwd" to cwd, "failure" to "workspace_root_not_found")
    val directory = input.string("directoryPath")!!
    val base = if (directory.isEmpty()) cwd else "$cwd/$directory"
    if (base in forbidden || directory.isNotEmpty() && nodes.keys.none { it.startsWith("$base/") }) {
      return fail("ProjectListEntriesError", "Failed to list workspace entries in '$cwd'.", "cwd" to cwd, "failure" to "directory_list_failed")
    }
    val children = LinkedHashMap<String, Boolean>()
    for (path in nodes.keys) if (path.startsWith("$base/")) {
      val rest = path.substring(base.length + 1)
      if (!rest.startsWith(".git/")) children[rest.substringBefore('/')] = '/' in rest
    }
    return entries(children.map { (name, folder) -> Triple(if (directory.isEmpty()) name else "$directory/$name", folder, isIgnored("$base/$name")) }, truncated = false)
  }

  private fun search(input: JsonObject): Reply {
    val cwd = input.string("cwd")!!.trimEnd('/')
    if (!rootExists(cwd)) return fail("ProjectSearchEntriesError", "Failed to search workspace entries in '$cwd'.", "cwd" to cwd, "failure" to "workspace_root_not_found")
    val query = input.string("query")!!.lowercase().filterNot { it == ' ' }
    val limit = (input["limit"] as JsonPrimitive).intOrNull!!
    val all = LinkedHashMap<String, Boolean>()
    for (path in nodes.keys) if (path.startsWith("$cwd/") && !isIgnored(path)) {
      val relative = path.substring(cwd.length + 1)
      var at = relative.indexOf('/')
      while (at >= 0) {
        all[relative.substring(0, at)] = true
        at = relative.indexOf('/', at + 1)
      }
      all[relative] = false
    }
    val found = all.entries.mapNotNull { (path, folder) -> score(path.lowercase(), query)?.let { Triple(it, path, folder) } }.sortedWith(compareBy({ it.first }, { it.second.length }, { it.second }))
    return entries(found.take(limit).map { Triple(it.second, it.third, false) }, truncated = found.size > limit)
  }

  private fun score(path: String, query: String): Int? {
    val name = path.substringAfterLast('/')
    if (name == query) return 0
    if (name.startsWith(query)) return 1
    if (query in name) return 2
    if (query in path) return 3
    var at = 0
    for (char in query) at = path.indexOf(char, at).also { if (it < 0) return null } + 1
    return 4
  }

  private fun entries(found: List<Triple<String, Boolean, Boolean>>, truncated: Boolean): Reply =
    Reply.Success(
      JsonObject(
        linkedMapOf(
          "entries" to
            JsonArray(
              found.map { (path, folder, ignored) ->
                JsonObject(LinkedHashMap<String, JsonPrimitive>().apply {
                  put("path", JsonPrimitive(path))
                  put("kind", JsonPrimitive(if (folder) "directory" else "file"))
                  if (ignored) put("ignored", JsonPrimitive(true))
                })
              }
            ),
          "truncated" to JsonPrimitive(truncated),
        )
      )
    )

  private fun read(input: JsonObject): Reply {
    val cwd = input.string("cwd")!!.trimEnd('/')
    val asked = input.string("relativePath")!!
    fun refused(failure: String, operation: String? = null, cause: String? = null) =
      Reply.Fail(
        JsonObject(LinkedHashMap<String, JsonElement>().apply {
          put("_tag", JsonPrimitive("ProjectReadFileError"))
          put("cwd", JsonPrimitive(cwd))
          put("relativePath", JsonPrimitive(asked))
          put("failure", JsonPrimitive(failure))
          if (operation != null) put("operation", JsonPrimitive(operation))
          put("message", JsonPrimitive("Failed to read workspace file '$asked' in '$cwd'."))
          if (cause != null) put("cause", JsonObject(mapOf("name" to JsonPrimitive("WorkspaceFileSystemOperationError"), "message" to JsonPrimitive(""), "cause" to JsonObject(mapOf("name" to JsonPrimitive("Error"), "message" to JsonPrimitive(cause))))))
        })
      )
    val allowMissing = (input["allowMissing"] as? JsonPrimitive)?.booleanOrNull == true
    val absent = contents(asked, "", 0, truncated = false, "exists" to false)
    val isAbsolute = asked.startsWith("/") || asked.startsWith("~/")
    val written = if (asked.startsWith("~/")) HOME + asked.drop(1) else if (isAbsolute) asked else resolved("$cwd/$asked")
    if (!isAbsolute && !written.startsWith("$cwd/")) return refused("workspace_path_outside_root")
    if (!isAbsolute && !rootExists(cwd)) return if (allowMissing) absent else refused("operation_failed", "realpath-workspace-root", "ENOENT: no such file or directory, realpath '$cwd'")
    val path = followed(written)
    val node = nodes[path]
    if (path in forbidden) return refused("operation_failed", "open", "EACCES: permission denied, open '$path'")
    if (node == null) {
      if (nodes.keys.any { it.startsWith("$path/") }) return refused("path_not_file")
      if (allowMissing) return absent
      return refused("operation_failed", "realpath-target", "ENOENT: no such file or directory, realpath '$path'")
    }
    val cut = node.bytes.size > READ_BYTES
    val head = if (cut) node.bytes.copyOf(READ_BYTES) else node.bytes
    val text = if (head.any { it == 0.toByte() }) null else decoded(head, cut)
    if (text == null) return refused("binary_file")
    val leadsOutside = !isAbsolute && !path.startsWith("${followed(cwd)}/")
    return if (leadsOutside) contents(asked, text, node.bytes.size, cut, "readOnly" to true) else contents(asked, text, node.bytes.size, cut)
  }

  private fun decoded(bytes: ByteArray, cut: Boolean): String? {
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    val out = java.nio.CharBuffer.allocate(bytes.size)
    val result = decoder.decode(ByteBuffer.wrap(bytes), out, !cut)
    try {
      if (result.isError) result.throwException()
    } catch (invalid: CharacterCodingException) {
      return null
    }
    out.flip()
    return out.toString().removePrefix("\uFEFF")
  }

  private fun contents(path: String, text: String, size: Int, truncated: Boolean, vararg more: Pair<String, Boolean>): Reply =
    Reply.Success(
      JsonObject(
        linkedMapOf("relativePath" to JsonPrimitive(path), "contents" to JsonPrimitive(text), "byteLength" to JsonPrimitive(size), "truncated" to JsonPrimitive(truncated)) +
          more.associate { (key, value) -> key to JsonPrimitive(value) }
      )
    )

  private fun asset(resource: JsonObject): Reply {
    val path = resource.string("path")!!
    val name = path.substringAfterLast('/')
    val node = nodes[followed(path)] ?: return fail("AssetWorkspaceAssetNotFoundError", "The file was not found.")
    val type = TYPES[name.substringAfterLast('.', "").lowercase()]
    if (resource.string("disposition") != "attachment" && type == null) return fail("AssetPreviewTypeValidationError", "This file type cannot be previewed.")
    return Reply.Success(
      JsonObject(
        linkedMapOf(
          "relativeUrl" to JsonPrimitive(attachments.serve(name, type ?: "application/octet-stream", node.bytes)),
          "expiresAt" to JsonPrimitive(System.currentTimeMillis() + 3_600_000),
          "fileRevision" to JsonPrimitive("${node.bytes.size}-${node.revision}"),
        )
      )
    )
  }

  /** As `path.resolve` does it, by the letters of [path] alone. */
  private fun resolved(path: String): String = walked(path) { it }

  /** As `realpath` does it: each link is followed before a `..` after it climbs. */
  private fun followed(path: String): String = walked(path) { at -> links[at]?.let(::followed) ?: at }

  private inline fun walked(path: String, step: (String) -> String): String {
    var at = ""
    for (part in path.split('/')) if (part == "..") at = at.substringBeforeLast('/', "") else if (part.isNotEmpty() && part != ".") at = step("$at/$part")
    return at
  }

  private fun fail(tag: String, message: String, vararg fields: Pair<String, String>): Reply =
    Reply.Fail(JsonObject(linkedMapOf("_tag" to JsonPrimitive(tag)) + fields.associate { (key, value) -> key to JsonPrimitive(value) } + ("message" to JsonPrimitive(message))))

  companion object {
    const val LIST = "projects.listEntries"
    const val SEARCH = "projects.searchEntries"
    const val READ = "projects.readFile"
    const val READ_BYTES = 1024 * 1024
    private const val HOME = "/Users/fake"
    private val TYPES = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp", "svg" to "image/svg+xml", "html" to "text/html", "pdf" to "application/pdf")
  }
}
