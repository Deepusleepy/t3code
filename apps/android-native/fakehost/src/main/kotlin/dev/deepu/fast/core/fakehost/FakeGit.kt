package dev.deepu.fast.core.fakehost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The host's Git repositories as `vcs.listRefs` lists them, the checked-out branch first and the default one next, and what
 * `orchestration.launchThread` checks before it makes a new worktree: a Git project always needs a branch to start from, and
 * that branch has to exist unless the repository has no commit at all. A folder that is no repository needs none.
 */
class FakeGit internal constructor(private val lock: Any) {
  private class Repository(val branches: List<String>, val current: String?, val default: String?, val remote: List<String>)

  private val repositories = HashMap<String, Repository>()

  /** Whether the host leaves a request for branches unanswered. */
  @Volatile var silent = false

  /** Makes [root] a repository with the local [branches], none for one without a commit, and those only the remote has in [remote]. */
  fun init(root: String, branches: List<String> = listOf("main"), current: String? = branches.firstOrNull(), default: String? = "main", remote: List<String> = emptyList()) =
    synchronized(lock) { repositories[root] = Repository(branches, current, default, remote) }

  fun remove(root: String) {
    synchronized(lock) { repositories -= root }
  }

  internal fun register(host: FakeHost) {
    host.onCall(LIST) { request -> if (silent) Reply.Silent else synchronized(lock) { Reply.Success(list(request.payload)) } }
  }

  private fun list(input: JsonObject): JsonObject {
    val repository = repositories[input.string("cwd")!!]
    val names = repository?.run { (branches.map { it to false } + remote.map { "origin/$it" to true }) }.orEmpty()
    val sorted = names.sortedBy { (name, isRemote) -> if (!isRemote && name == repository?.current) 0 else if (repository.defaults(name, isRemote)) 1 else 2 }
    val query = input.string("query")
    val found = if (query == null) sorted else sorted.filter { query.lowercase() in it.first.lowercase() }
    val limit = (input["limit"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT
    return JsonObject(
      mapOf(
        "refs" to JsonArray(found.take(limit).map { (name, isRemote) -> ref(name, isRemote, !isRemote && name == repository?.current, repository.defaults(name, isRemote)) }),
        "isRepo" to JsonPrimitive(repository != null),
        "hasPrimaryRemote" to JsonPrimitive(repository?.remote?.isNotEmpty() == true),
        "nextCursor" to if (found.size > limit) JsonPrimitive(limit) else JsonNull,
        "totalCount" to JsonPrimitive(found.size),
      )
    )
  }

  private fun Repository?.defaults(name: String, isRemote: Boolean) = this?.default != null && name == if (isRemote) "origin/$default" else default

  private fun ref(name: String, isRemote: Boolean, current: Boolean, isDefault: Boolean): JsonElement =
    JsonObject(mapOf("name" to JsonPrimitive(name), "isRemote" to JsonPrimitive(isRemote), "current" to JsonPrimitive(current), "isDefault" to JsonPrimitive(isDefault), "worktreePath" to JsonNull))

  /** The name and words of the error that turns down a launch in [root], or null when nothing is wrong with where it starts. */
  internal fun refusal(root: String, strategy: JsonObject): Pair<String, String>? {
    if (strategy.string("type") != "worktree") return null
    val repository = repositories[root] ?: return null
    val base = strategy.string("baseRef") ?: return "ThreadLaunchBaseRefRequiredError" to "Select a base branch before sending in New worktree mode."
    val fromRemote = (strategy["startFromOrigin"] as? JsonPrimitive)?.booleanOrNull == true && base in repository.remote
    val exists = base == "HEAD" || base in repository.branches || fromRemote || base.removePrefix("origin/") in repository.remote || repository.branches.isEmpty()
    return if (exists) null else "ThreadLaunchBaseRefError" to "Base ref \"$base\" does not resolve to a commit in project \"${root.substringAfterLast('/')}\" ($root)."
  }

  companion object {
    const val LIST = "vcs.listRefs"
    private const val DEFAULT_LIMIT = 100
  }
}
