package dev.deepu.fast.core.git

import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers

internal object GitCodec {
  fun cwd(path: String) = """{"cwd":${quote(path)}}"""

  fun refs(path: String, query: String, cursor: Int?, refresh: Boolean) = buildString {
    append("""{"cwd":""")
    quote(this, path)
    append(""","limit":100""")
    if (query.isNotEmpty()) {
      append(""","query":""")
      quote(this, query)
    }
    if (cursor != null) append(""","cursor":""").append(cursor)
    if (refresh) append(""","refresh":true""")
    append('}')
  }

  fun switch(path: String, name: String, create: Boolean) = buildString {
    append("""{"cwd":""")
    quote(this, path)
    append(""","refName":""")
    quote(this, name)
    if (create) append(""","switchRef":true""")
    append('}')
  }

  fun createWorktree(root: String, base: String, name: String) =
    """{"cwd":${quote(root)},"refName":${quote(base)},"newRefName":${quote(name)},"path":null}"""

  fun createdWorktree(r: JsonReader): CreatedWorktree {
    var created: CreatedWorktree? = null
    r.fields { key ->
      if (key != "worktree") r.skipValue() else {
        var path: String? = null
        var branch: String? = null
        r.fields {
          when (it) {
            "path" -> path = r.readString()
            "refName" -> branch = r.readString()
            else -> r.skipValue()
          }
        }
        created = CreatedWorktree(
          path?.takeIf { it.isNotBlank() && '\u0000' !in it } ?: r.fail("Invalid worktree path"),
          branch?.takeIf(::validBranchName) ?: r.fail("Invalid worktree branch"),
        )
      }
    }
    return created ?: r.fail("Missing worktree")
  }

  fun metadata(workspace: Workspace, worktree: String?, expectedBranch: String?, branch: String?, id: String, newPath: String? = null) = buildString {
    append("""{"type":"thread.metadata.update","commandId":""")
    quote(this, id)
    append(""","threadId":""")
    quote(this, workspace.thread.value)
    if (newPath == null) append(""","expectedWorktreePath":""").append(worktree?.let { quote(it) } ?: "null")
    append(""","expectedBranch":""").append(expectedBranch?.let { quote(it) } ?: "null")
    if (newPath != null) append(""","worktreePath":""").append(quote(newPath))
    append(""","branch":""").append(branch?.let { quote(it) } ?: "null")
    append('}')
  }

  fun stacked(workspace: Workspace, id: String, action: String, branch: String, message: String?, paths: Set<String>? = null) = buildString {
    append("""{"actionId":""")
    quote(this, id)
    append(""","cwd":""")
    quote(this, workspace.root)
    append(""","action":""")
    quote(this, action)
    append(""","expectedBranch":""")
    quote(this, branch)
    append(""","threadId":""")
    quote(this, workspace.thread.value)
    if (paths != null) {
      require(paths.isNotEmpty())
      append(""","filePaths":[""")
      paths.forEachIndexed { index, path ->
        if (index > 0) append(',')
        quote(this, path)
      }
      append(']')
    }
    if (message != null) {
      append(""","commitMessage":""")
      quote(this, message.trim())
    }
    append('}')
  }

  private object Status : KeyTable("VcsStatus") {
    val repo = required("isRepo")
    val ref = required("refName")
    val protected = key("isProtectedRef")
    val default = required("isDefaultRef")
    val upstream = required("hasUpstream")
    val ahead = required("aheadCount")
    val behind = required("behindCount")
    val dirty = required("hasWorkingTreeChanges")
    val tree = required("workingTree")
  }

  fun status(r: JsonReader): GitStatus {
    var repo = false
    var branch: String? = null
    var default = false
    var protected = false
    var upstream = false
    var ahead = 0
    var behind = 0
    var dirty = false
    var root: String? = null
    var changed: Int? = null
    var staged: Int? = null
    var omitted = false
    var files = 0
    val paths = linkedSetOf<String>()
    r.readMembers(Status) {
      when (it) {
        Status.repo -> repo = r.readBoolean()
        Status.ref -> branch = r.readStringOrNull()
        Status.protected -> protected = r.readBoolean()
        Status.default -> default = r.readBoolean()
        Status.upstream -> upstream = r.readBoolean()
        Status.ahead -> ahead = r.readIndex()
        Status.behind -> behind = r.readIndex()
        Status.dirty -> dirty = r.readBoolean()
        Status.tree -> r.fields { key ->
          when (key) {
            "rootPath" -> root = r.readString()
            "fileCount" -> changed = r.readIndex()
            "filesOmitted" -> omitted = r.readBoolean()
            "stagedFileCount" -> staged = r.readIndex()
            "files" -> {
              r.beginArray()
              while (r.nextElement()) {
                r.fields { field ->
                  if (field == "path") {
                    val path = r.readString()
                    if (path.isNotBlank() && !path.startsWith('/') && '\u0000' !in path &&
                      path.split('/').none { it == ".." || it == "." || it.isEmpty() }) paths.add(path)
                  } else r.skipValue()
                }
                files++
              }
            }
            else -> r.skipValue()
          }
        }
      }
    }
    val count = changed ?: files.takeUnless { omitted || dirty && files == 0 }
    return GitStatus(repo, branch, default, upstream, ahead, behind, dirty, count, staged, root,
      if (!omitted && count == paths.size && files == count) paths.toList() else emptyList(), protected)
  }

  fun branches(r: JsonReader): GitPage {
    var next: Int? = null
    var refs: List<GitBranch>? = null
    r.fields { key ->
      when (key) {
        "nextCursor" -> if (!r.readNull()) next = r.readIndex()
        "refs" -> refs = buildList {
          r.beginArray()
          while (r.nextElement()) {
            var name: String? = null
            var remote = false
            var current = false
            var path: String? = null
            r.readMembers(Ref) {
              when (it) {
                Ref.name -> name = r.readString()
                Ref.remote -> remote = r.readBoolean()
                Ref.current -> current = r.readBoolean()
                Ref.path -> path = r.readStringOrNull()
              }
            }
            add(GitBranch(name ?: r.fail("Missing branch name"), remote, current, path))
          }
        }
        else -> r.skipValue()
      }
    }
    return GitPage(refs ?: r.fail("Missing branches"), next)
  }

  private object Ref : KeyTable("VcsRef") {
    val name = required("name")
    val remote = key("isRemote")
    val current = required("current")
    val path = required("worktreePath")
  }

  data class Checkout(val branch: String?)

  fun switched(r: JsonReader): Checkout {
    var branch: String? = null
    var found = false
    r.fields {
      if (it == "refName") {
        branch = r.readStringOrNull()
        found = true
      } else r.skipValue()
    }
    if (!found) r.fail("Missing checkout result")
    return Checkout(branch)
  }

  fun pulled(r: JsonReader): String {
    var status: String? = null
    r.fields { if (it == "status") status = r.readString() else r.skipValue() }
    return when (status) {
      "pulled" -> "Pulled latest changes"
      "skipped_up_to_date" -> "Already up to date"
      else -> r.fail("Missing pull result")
    }
  }

  fun event(r: JsonReader, id: String, action: String, operation: GitOperation, progress: (String) -> Unit): GitResult? {
    var kind: String? = null
    var actionId: String? = null
    var received: String? = null
    var label: String? = null
    var message: String? = null
    var title: String? = null
    var description: String? = null
    var url: String? = null
    r.fields { key ->
      when (key) {
        "kind" -> kind = r.readString()
        "actionId" -> actionId = r.readString()
        "action" -> received = r.readString()
        "label" -> label = r.readString()
        "message" -> message = r.readString()
        "result" -> r.fields { part ->
          when (part) {
            "pr" -> r.fields { if (it == "url") url = r.readString() else r.skipValue() }
            "toast" -> r.fields {
              when (it) {
                "title" -> title = r.readString()
                "description" -> description = r.readString()
                else -> r.skipValue()
              }
            }
            else -> r.skipValue()
          }
        }
        else -> r.skipValue()
      }
    }
    if (id != actionId || action != received) r.fail("Unexpected Git action")
    when (kind) {
      "phase_started" -> label?.let(progress)
      "action_failed" -> error(message ?: "Git action failed")
      "action_finished" -> return GitResult(operation, listOfNotNull(title ?: r.fail("Missing result"), description).joinToString("\n"), url)
    }
    return null
  }

  fun failure(failure: ExitResult.Failure): String {
    val cause = failure.causes.filterIsInstance<FailureCause.Fail>().firstOrNull() ?: return "Git request failed"
    var detail: String? = null
    var reason: String? = null
    try {
      val r = JsonReader(cause.raw)
      r.fields {
        when (it) {
          "message", "detail" -> detail = r.readStringOrNull()
          "reason" -> reason = r.readStringOrNull()
          else -> r.skipValue()
        }
      }
    } catch (_: WireFault) {
      return "Git request failed"
    }
    return listOfNotNull(detail ?: cause.tag ?: "Git request failed", reason?.replace('_', ' ')).joinToString(" · ")
  }

  private inline fun JsonReader.fields(read: (String) -> Unit) {
    beginObject()
    while (true) read(nextKeyString() ?: break)
  }
}
