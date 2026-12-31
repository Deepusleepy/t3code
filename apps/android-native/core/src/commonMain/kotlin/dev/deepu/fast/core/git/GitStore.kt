package dev.deepu.fast.core.git

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.DispatchDenied
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.lane.wire.Dispatched
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

fun T3Core.git(workspace: Workspace, worktreePath: String?): GitStore? {
  val registry = this as? Registry ?: return null
  val port = registry.port(workspace.environment) ?: return null
  val engine = registry.engines.firstOrNull { it.owner.env == workspace.environment } ?: return null
  return GitStore(workspace, worktreePath, port.sessions) { scope ->
    engine.grantLease.isCurrent && engine.permissions.allows(scope) && engine.mayRead(workspace.thread) &&
      registry.port(workspace.environment) === port &&
      (scope == READ || registry.tools(workspace.environment).let { tools ->
        try {
          tools.workspace(workspace.thread) == workspace
        } finally {
          tools.close()
        }
      })
  }
}

private const val READ = "orchestration:read"
private const val WRITE = "source-control:write"
private const val OPERATE = "orchestration:operate"
private const val UNCERTAIN = "The host did not confirm the result. Check Git status before retrying."
private val writes = MutableStateFlow(emptySet<Pair<EnvironmentId, String>>())

@OptIn(ExperimentalUuidApi::class)
private fun newId() = Uuid.random().toString()

private fun Exception.problem(): String = when (this) {
  is CancellationException -> throw this
  is RpcFailed -> GitCodec.failure(failure)
  is DispatchDenied -> "This workspace or its permissions changed. Reopen Git."
  is ConnectionLost, is ReplyTimeout -> UNCERTAIN
  is WireFault -> "Could not read the Git response. Refresh before retrying."
  else -> message ?: "Git request failed"
}

/** Call on the UI dispatcher. Run observe once while the sheet is visible. Cancellation releases its requests and never replays writes. */
class GitStore internal constructor(
  private val workspace: Workspace,
  private val worktree: String?,
  private val sessions: StateFlow<SessionPort?>,
  private val allowed: (String) -> Boolean,
) {
  private val model = MutableStateFlow(GitState())
  val state = model.asStateFlow()
  private var live: Connection? = null
  private var reading: Job? = null
  private var listing: Job? = null

  suspend fun observe() {
    try {
      sessions.collectLatest { session ->
        val interrupted = if (state.value.busy != null) UNCERTAIN else state.value.error
        live = null
        if (session == null || session.ended.isCompleted || !allowed(READ)) {
          model.value = GitState(statusError = if (session == null || session.ended.isCompleted) "Host offline" else "Git access denied", error = interrupted)
          return@collectLatest
        }
        coroutineScope {
          live = Connection(this, session)
          model.value = GitState(query = state.value.query, error = interrupted)
          refresh()
          awaitCancellation()
        }
      }
    } finally {
      live = null
      model.value = GitState()
    }
  }

  fun refresh() {
    val connection = live ?: return
    if (state.value.busy != null) return
    reading?.cancel()
    model.update { it.copy(refreshing = true, statusError = null) }
    reading = connection.scope.launch {
      try {
        val status = connection.call("vcs.refreshStatus", GitCodec.cwd(workspace.root), READ, GitCodec::status)
        val write = allowed(WRITE)
        model.update { it.copy(status = status, refreshing = false, canWrite = write, canSwitch = write && allowed(OPERATE)) }
      } catch (e: Exception) {
        val error = e.problem()
        model.update { it.copy(refreshing = false, statusError = error, canWrite = false, canSwitch = false) }
      }
    }
    list(refresh = true)
  }

  fun search(query: String) {
    if (live == null || state.value.query == query || query.length > 4096) return
    model.update { it.copy(query = query, branches = emptyList(), next = null) }
    list(debounce = true)
  }

  fun more() {
    if (!state.value.searching) list(cursor = state.value.next ?: return)
  }

  private fun list(cursor: Int? = null, refresh: Boolean = false, debounce: Boolean = false) {
    val connection = live ?: return
    listing?.cancel()
    val query = state.value.query.trim { it <= ' ' }
    model.update { it.copy(searching = true, branchError = null) }
    listing = connection.scope.launch {
      try {
        if (debounce && query.isNotEmpty()) delay(180)
        val payload = GitCodec.refs(workspace.root, query, cursor, refresh)
        val page = connection.call("vcs.listRefs", payload, READ, GitCodec::branches)
        model.update {
          val refs = if (cursor == null) page.refs else (it.branches + page.refs).distinctBy { ref -> ref.remote to ref.name }
          it.copy(branches = refs, next = page.next?.takeIf { n -> n > (cursor ?: 0) }, searching = false)
        }
      } catch (e: Exception) {
        val error = e.problem()
        model.update { it.copy(searching = false, branchError = error) }
      }
    }
  }

  fun submit(action: GitAction, expectedBranch: String?) {
    val connection = live ?: return
    val before = state.value
    val status = before.status ?: return
    if (!before.ready || !connection.scope.isActive) return
    val problem = when {
      expectedBranch != status.branch -> "The branch changed. Check the current branch."
      action is GitAction.Create && !validBranchName(action.name) -> "Enter a valid branch name."
      action is GitAction.Checkout && (action.branch.current || action.branch !in before.branches || action.branch.worktree != null) -> "Branch is unavailable."
      action is GitAction.Commit && !validCommitMessage(action.message) -> "Enter a commit message of up to 10,000 characters."
      action is GitAction.Commit && !status.dirty -> "No changes to commit."
      action is GitAction.Checkout || action is GitAction.Create -> if (!before.canSwitch) "Branch changes are not permitted." else null
      expectedBranch == null -> "Switch to a branch first."
      else -> null
    }
    if (problem != null) {
      model.update { it.copy(error = problem, result = null) }
      return
    }
    val key = workspace.environment to (status.root ?: workspace.root)
    while (true) {
      val active = writes.value
      if (key in active) {
        model.update { it.copy(error = "Another Git action is running in this workspace.", result = null) }
        return
      }
      if (writes.compareAndSet(active, active + key)) break
    }
    model.update { it.copy(busy = action.operation, result = null, error = null) }
    connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        val result = connection.run(action, expectedBranch)
        model.update { it.copy(result = result) }
      } catch (e: Exception) {
        val message = e.problem()
        model.update { it.copy(error = message) }
      } finally {
        writes.update { it - key }
        if (isActive) {
          model.update { it.copy(busy = null, progress = null) }
          refresh()
        }
      }
    }
  }

  private inner class Connection(val scope: CoroutineScope, val session: SessionPort) {
    fun valid(permission: String) = scope.isActive && session === sessions.value && !session.ended.isCompleted && allowed(permission)

    suspend fun <T> call(tag: String, payload: String, permission: String, read: (JsonReader) -> T): T {
      val context = currentCoroutineContext()
      val value = session.guardedCall(tag, payload, read) { context.isActive && valid(permission) }
      context.ensureActive()
      if (!valid(READ)) throw DispatchDenied()
      return value
    }

    suspend fun run(action: GitAction, branch: String?): GitResult {
      val op = action.operation
      return when (action) {
        is GitAction.Checkout, is GitAction.Create -> {
          if (!valid(OPERATE)) throw DispatchDenied()
          val create = action is GitAction.Create
          val name = if (action is GitAction.Create) action.name else (action as GitAction.Checkout).branch.name
          val payload = GitCodec.switch(workspace.root, name, create)
          val ref = call(if (create) "vcs.createRef" else "vcs.switchRef", payload, WRITE, GitCodec::switched).branch
          val message = if (ref == null) "Detached HEAD" else "Switched to $ref"
          try {
            call("orchestration.dispatchCommand", GitCodec.metadata(workspace, worktree, ref, newId()), OPERATE, Dispatched::read)
          } catch (e: Exception) {
            error("$message. Could not update the thread. ${e.problem()}")
          }
          GitResult(op, message)
        }
        GitAction.Pull -> GitResult(op, call("vcs.pull", GitCodec.cwd(workspace.root), WRITE, GitCodec::pulled))
        GitAction.Push -> stacked("push", op, requireNotNull(branch))
        GitAction.CreatePr -> stacked("create_pr", op, requireNotNull(branch))
        is GitAction.Commit -> stacked(if (action.push) "commit_push" else "commit", op, requireNotNull(branch), action.message)
      }
    }

    suspend fun stacked(action: String, op: GitOperation, branch: String, message: String? = null): GitResult {
      val id = newId()
      val payload = GitCodec.stacked(workspace, id, action, branch, message)
      val chunks = Channel<JsonReader>(WireSession.MAX_ACK_WINDOW * 2)
      if (!valid(WRITE)) throw DispatchDenied()
      val stream = session.subscribe("git.runStackedAction", payload, object : StreamSink {
        override fun chunk(text: String, start: Int, end: Int) {
          if (!chunks.trySend(JsonReader(text, start, end)).isSuccess) chunks.close(WireFault("Git stream overflow"))
        }

        override fun ended(end: StreamEnd) {
          chunks.close(when (end) {
            StreamEnd.Completed -> null
            StreamEnd.Lost -> IllegalStateException(UNCERTAIN)
            is StreamEnd.Refused -> RpcFailed("git.runStackedAction", end.failure)
          })
        }
      })
      try {
        var result: GitResult? = null
        for (r in chunks) {
          currentCoroutineContext().ensureActive()
          if (!valid(READ)) error(UNCERTAIN)
          r.beginArray()
          while (r.nextElement()) {
            result = GitCodec.event(r, id, action, op) { label -> model.update { it.copy(progress = label) } } ?: result
          }
          r.expectEnd()
          stream.caughtUp()
          stream.ack()
        }
        return result ?: error(UNCERTAIN)
      } finally {
        stream.cancel()
        chunks.cancel()
      }
    }
  }
}
