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
  val registry = runtime as? Registry ?: return null
  val port = registry.port(workspace.environment) ?: return null
  val engine = registry.engines.firstOrNull { it.owner.env == workspace.environment } ?: return null
  fun savedBranch(): String? {
    val row = engine.shell.value.state?.threads?.get(workspace.thread.value)
    if (row != null) return row.branch
    val meta = engine.threadView(workspace.thread)?.value?.state?.meta ?: throw DispatchDenied()
    return meta.branch
  }
  fun projectRoot(): String {
    val shell = engine.shell.value.state ?: throw DispatchDenied()
    val project = shell.threads[workspace.thread.value]?.projectId
      ?: engine.threadView(workspace.thread)?.value?.state?.meta?.projectId ?: throw DispatchDenied()
    return shell.projects[project.value]?.workspaceRoot ?: throw DispatchDenied()
  }
  val thread = engine.threadView(workspace.thread)
  fun worktreeBlocker(): String? {
    val shell = engine.shell.value
    val row = shell.state?.threads?.get(workspace.thread.value)
    val detail = engine.threadView(workspace.thread)?.value
    if (row?.activeRunId != null || row?.activityLive == true || row?.status?.isActive == true ||
      detail?.state?.runs?.any { it.status.isActive } == true) return ACTIVE_RUN
    if (shell.confirmedSession == null || detail?.confirmedSession !== shell.confirmedSession || detail?.state == null) {
      return "Wait for the thread to reconnect."
    }
    if (detail.state.meta.worktreePath != worktreePath || row != null && row.worktreePath != worktreePath) {
      return "The worktree changed. Reopen Git."
    }
    return null
  }
  val shellUpdates = engine.shell.distinctUntilChangedBy { it.confirmedSession to it.state?.threads?.get(workspace.thread.value) }
  val runUpdates = if (thread == null) shellUpdates else merge(shellUpdates, thread)
  return GitStore(workspace, worktreePath, port.sessions, ::savedBranch, ::projectRoot, ::worktreeBlocker, runUpdates) { scope ->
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

internal const val ACTIVE_RUN = "Wait for the active run to finish before switching worktrees."
private const val READ = "orchestration:read"
private const val WRITE = "source-control:write"
private const val OPERATE = "orchestration:operate"
private const val UNCERTAIN = "The host did not confirm the previous Git action. Check Git status before retrying."
private const val BRANCH_CHANGED = "The branch changed. Check the current branch."
private class Unconfirmed : Exception(UNCERTAIN)
private typealias CheckoutKey = Pair<EnvironmentId, String>
private data class DraftKey(val workspace: Workspace, val root: String, val branch: String?)
private const val MAX_DRAFTS = 16
private val drafts = MutableStateFlow(emptyMap<DraftKey, GitDraft>())
private data class LinkKey(val workspace: Workspace, val worktree: String?, val sessions: StateFlow<SessionPort?>)
private data class PendingLink(val created: CreatedWorktree, val expectedBranch: String?, val commandId: String)
private val links = MutableStateFlow(emptyMap<LinkKey, PendingLink>())
private val writes = MutableStateFlow(emptySet<CheckoutKey>())
private val unconfirmed = MutableStateFlow(emptySet<CheckoutKey>())
private val observers = MutableStateFlow(emptySet<GitStore>())

@OptIn(ExperimentalUuidApi::class)
private fun newId() = Uuid.random().toString()

private fun Exception.problem(): String = when (this) {
  is CancellationException -> throw this
  is RpcFailed -> GitCodec.failure(failure)
  is DispatchDenied -> "This workspace or its permissions changed. Reopen Git."
  is ConnectionLost, is ReplyTimeout -> "The host did not respond. Refresh and try again."
  is WireFault -> "Could not read the Git response. Refresh before retrying."
  else -> message ?: "Git request failed"
}

class GitStore internal constructor(
  private val workspace: Workspace,
  private val worktree: String?,
  private val sessions: StateFlow<SessionPort?>,
  private val savedBranch: () -> String?,
  private val projectRoot: () -> String = { workspace.root },
  private val worktreeBlocker: () -> String? = { null },
  private val runUpdates: Flow<*> = emptyFlow<Unit>(),
  private val allowed: (String) -> Boolean,
) {
  private val linkKey = LinkKey(workspace, worktree, sessions)
  private val model = MutableStateFlow(GitState())
  val state = model.asStateFlow()
  private var live: Connection? = null
  private var reading: Job? = null
  private var listing: Job? = null

  private fun checkout(status: GitStatus? = state.value.status) = workspace.environment to (status?.root ?: workspace.root)

  private fun draftKey(status: GitStatus) = DraftKey(workspace, status.root ?: workspace.root, status.branch)

  private fun draftFor(status: GitStatus): GitDraft {
    val saved = drafts.value
    return saved[draftKey(status)] ?: if (saved.size < MAX_DRAFTS) GitDraft() else GitDraft(excluded = status.files.toSet())
  }

  fun editDraft(status: GitStatus, change: (GitDraft) -> GitDraft) {
    if (state.value.status != status) return
    val key = draftKey(status)
    val savedDrafts = drafts.updateAndGet { saved ->
      val draft = change(saved[key] ?: state.value.draft)
      val remaining = saved - key
      if (draft == GitDraft() && saved.size < MAX_DRAFTS) return@updateAndGet remaining
      val bounded = if (remaining.size < MAX_DRAFTS) remaining else remaining - remaining.keys.first()
      bounded + (key to draft)
    }
    model.update { if (it.status == status) it.copy(draft = savedDrafts[key] ?: GitDraft()) else it }
  }

  private fun invalidate(key: CheckoutKey) {
    if (checkout() != key) return
    model.update { it.copy(result = null, error = UNCERTAIN.takeIf { key in unconfirmed.value }) }
    refresh()
  }

  suspend fun observe() {
    observers.update { it + this }
    try {
      sessions.collectLatest { session ->
        val interrupted = if (checkout() in unconfirmed.value) UNCERTAIN else state.value.error
        live = null
        if (session == null || session.ended.isCompleted || !allowed(READ)) {
          model.value = GitState(statusError = if (session == null || session.ended.isCompleted) "Host offline" else "Git access denied", error = interrupted)
          return@collectLatest
        }
        coroutineScope {
          live = Connection(this, session)
          model.value = GitState(
            query = state.value.query, error = interrupted, unlinked = links.value[linkKey]?.created,
            worktreeBlocker = worktreeBlocker(),
          )
          launch {
            runUpdates.map { worktreeBlocker() }.distinctUntilChanged().collect { blocker ->
              model.update { state ->
                state.copy(worktreeBlocker = blocker, error = state.error?.takeUnless { it == state.worktreeBlocker && it != blocker })
              }
            }
          }
          refresh()
          awaitCancellation()
        }
      }
    } finally {
      live = null
      observers.update { it - this }
    }
  }

  fun refresh() {
    val connection = live ?: return
    if (state.value.busy != null) return
    reading?.cancel()
    model.update { it.copy(refreshing = true, statusError = null) }
    reading = connection.scope.launch {
      try {
        val status = connection.status()
        val write = allowed(WRITE)
        val warning = UNCERTAIN.takeIf { checkout(status) in unconfirmed.value }
        model.update {
          val error = it.error?.takeUnless { message -> message == UNCERTAIN } ?: warning
          it.copy(status = status, draft = draftFor(status), unlinked = links.value[linkKey]?.created, refreshing = false, canWrite = write, canSwitch = write && allowed(OPERATE), error = error)
        }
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
          val refs = (if (cursor == null) page.refs else it.branches + page.refs).distinctBy { ref -> ref.remote to ref.name }
          it.copy(branches = refs, next = page.next?.takeIf { n -> n > (cursor ?: 0) }, searching = false)
        }
      } catch (e: Exception) {
        val error = e.problem()
        model.update { it.copy(searching = false, branchError = error) }
      }
    }
  }

  fun dismissLink(target: CreatedWorktree) {
    if (state.value.busy != null || checkout() in writes.value) return
    links.update { if (it[linkKey]?.created == target) it - linkKey else it }
    model.update { if (it.unlinked == target) it.copy(unlinked = null, error = null) else it }
  }

  fun submit(action: GitAction, expectedBranch: String?) {
    val connection = live ?: return
    val before = state.value
    val status = before.status ?: return
    if (!before.ready || !connection.scope.isActive) return
    val problem = when {
      expectedBranch != status.branch -> BRANCH_CHANGED
      action is GitAction.CreateWorktree && (expectedBranch == null || !validBranchName(action.name) || action.name == expectedBranch) -> "Enter a new branch name."
      action is GitAction.CreateWorktree && linkKey in links.value -> "Link the existing worktree first."
      action == GitAction.RetryLink && links.value[linkKey]?.created != before.unlinked -> "The worktree changed. Refresh Git."
      action == GitAction.RetryLink && before.unlinked == null -> "No worktree to link."
      action is GitAction.CreateWorktree || action == GitAction.RetryLink ->
        if (!before.canSwitch) "Worktree changes are not permitted." else worktreeBlocker()
      action is GitAction.Create && !validBranchName(action.name) -> "Enter a valid branch name."
      action is GitAction.Checkout && (action.branch.current || action.branch !in before.branches || action.branch.worktree != null) -> "Branch is unavailable."
      action is GitAction.Commit && action.message != null && !validCommitMessage(action.message) -> "Enter a commit message of up to 10,000 characters."
      action is GitAction.Commit && (!status.accepts(action.paths) ||
        (action.paths ?: status.files).any { it in before.draft.excluded }) -> "Review the selected files before committing."
      action is GitAction.Commit && !status.dirty -> "No changes to commit."
      action is GitAction.Checkout || action is GitAction.Create -> if (!before.canSwitch) "Branch changes are not permitted." else null
      expectedBranch == null -> "Switch to a branch first."
      else -> null
    }
    if (problem != null) {
      model.update { it.copy(error = problem, result = null) }
      return
    }
    val key = checkout(status)
    while (true) {
      val active = writes.value
      if (key in active) {
        model.update { it.copy(error = "Another Git action is running in this workspace.", result = null) }
        return
      }
      if (writes.compareAndSet(active, active + key)) break
    }
    model.update { it.copy(busy = action.operation, result = null, error = null) }
    val job = connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
      var dispatched = false
      try {
        val latest = connection.status()
        if (!latest.isRepo || checkout(latest) != key || latest.branch != expectedBranch) error(BRANCH_CHANGED)
        if ((action is GitAction.Commit || action == GitAction.Push) && latest.guarded && !status.guarded) error(BRANCH_CHANGED)
        if (action is GitAction.Commit) {
          val filesChanged = action.paths == null && latest.files.toSet() != status.files.toSet()
          if (filesChanged || !latest.dirty || !latest.accepts(action.paths)) {
            error("Changes were updated. Review the files before committing.")
          }
        }
        dispatched = true
        val result = connection.run(action, expectedBranch)
        if (action is GitAction.Commit) editDraft(status) {
          if (it == before.draft) it.copy(message = "") else it
        }
        unconfirmed.update { it - key }
        model.update { it.copy(result = result, query = if (action is GitAction.Create) "" else it.query) }
      } catch (e: Exception) {
        val pending = links.value[linkKey]?.takeIf { action is GitAction.CreateWorktree || action == GitAction.RetryLink }
        val uncertain = when (e) {
          is CancellationException, is ConnectionLost, is ReplyTimeout, is WireFault, is Unconfirmed -> dispatched
          else -> false
        }
        if (pending != null) {
          val message = if (e is CancellationException) "Link not confirmed." else e.problem()
          model.update { it.copy(unlinked = pending.created, error = message) }
        } else if (uncertain) {
          unconfirmed.update { it + key }
          model.update { it.copy(error = UNCERTAIN) }
        } else {
          val message = e.problem()
          model.update { it.copy(error = message) }
        }
        if (e is CancellationException) throw e
      } finally {
        model.update { it.copy(busy = null, progress = null) }
        if (isActive) refresh()
        if (dispatched) {
          for (other in observers.value) if (other !== this@GitStore) other.invalidate(key)
        }
      }
    }
    job.invokeOnCompletion { writes.update { it - key } }
  }

  private inner class Connection(val scope: CoroutineScope, val session: SessionPort) {
    fun valid(permission: String) = scope.isActive && session === sessions.value && !session.ended.isCompleted && allowed(permission)

    suspend fun status() = call("vcs.refreshStatus", GitCodec.cwd(workspace.root), READ, GitCodec::status)

    private fun checkWorktree() {
      worktreeBlocker()?.let { error(it) }
    }

    suspend fun <T> call(tag: String, payload: String, permission: String, read: (JsonReader) -> T, beforeSend: () -> Unit = {}): T {
      val context = currentCoroutineContext()
      val value = session.guardedCall(tag, payload, read) {
        if (!context.isActive || !valid(permission)) return@guardedCall false
        beforeSend()
        true
      }
      context.ensureActive()
      if (!valid(READ)) throw DispatchDenied()
      return value
    }

    suspend fun run(action: GitAction, branch: String?): GitResult {
      val op = action.operation
      return when (action) {
        is GitAction.CreateWorktree -> {
          val previous = savedBranch()
          val payload = GitCodec.createWorktree(projectRoot(), requireNotNull(branch), action.name)
          val created = session.guardedCall("vcs.createWorktree", payload, GitCodec::createdWorktree) {
            checkWorktree()
            valid(WRITE) && valid(OPERATE) && linkKey !in links.value
          }
          val pending = PendingLink(created, previous, newId())
          links.update {
            val kept = if (it.size < MAX_DRAFTS) it else it - it.keys.first()
            kept + (linkKey to pending)
          }
          link(pending, op)
        }
        GitAction.RetryLink -> link(links.value[linkKey] ?: throw DispatchDenied(), op)
        is GitAction.Checkout, is GitAction.Create -> {
          if (!valid(OPERATE)) throw DispatchDenied()
          val create = action is GitAction.Create
          val name = if (action is GitAction.Create) action.name else (action as GitAction.Checkout).branch.name
          val payload = GitCodec.switch(workspace.root, name, create)
          val previousThreadBranch = savedBranch()
          val ref = call(if (create) "vcs.createRef" else "vcs.switchRef", payload, WRITE, GitCodec::switched).branch
          val message = if (ref == null) "Detached HEAD" else "Switched to $ref"
          try {
            call("orchestration.dispatchCommand", GitCodec.metadata(workspace, worktree, previousThreadBranch, ref, newId()), OPERATE, Dispatched::read)
          } catch (e: Exception) {
            error("$message. Could not update the thread. ${e.problem()}")
          }
          GitResult(op, message)
        }
        GitAction.Pull -> GitResult(op, call("vcs.pull", GitCodec.cwd(workspace.root), WRITE, GitCodec::pulled))
        GitAction.Push -> stacked("push", op, requireNotNull(branch))
        GitAction.CreatePr -> stacked("create_pr", op, requireNotNull(branch))
        is GitAction.Commit -> stacked(if (action.push) "commit_push" else "commit", op, requireNotNull(branch), action.message, action.paths)
      }
    }

    private suspend fun link(pending: PendingLink, op: GitOperation): GitResult {
      val target = pending.created
      val payload = GitCodec.metadata(workspace, worktree, pending.expectedBranch, target.branch, pending.commandId, target.path)
      model.update { it.copy(progress = "Linking worktree…") }
      try {
        call("orchestration.dispatchCommand", payload, OPERATE, Dispatched::read, ::checkWorktree)
      } catch (e: RpcFailed) {
        val retry = pending.copy(commandId = newId())
        links.update { it + (linkKey to retry) }
        throw e
      }
      links.update { it - linkKey }
      model.update { it.copy(unlinked = null) }
      return GitResult(op, "Thread linked to ${target.path}")
    }

    suspend fun stacked(action: String, op: GitOperation, branch: String, message: String? = null, paths: Set<String>? = null): GitResult {
      val id = newId()
      val payload = GitCodec.stacked(workspace, id, action, branch, message, paths)
      val chunks = Channel<JsonReader>(WireSession.MAX_ACK_WINDOW * 2)
      if (!valid(WRITE)) throw DispatchDenied()
      val stream = session.subscribe("git.runStackedAction", payload, object : StreamSink {
        override fun chunk(text: String, start: Int, end: Int) {
          if (!chunks.trySend(JsonReader(text, start, end)).isSuccess) chunks.close(WireFault("Git stream overflow"))
        }

        override fun ended(end: StreamEnd) {
          chunks.close(when (end) {
            StreamEnd.Completed -> null
            StreamEnd.Lost -> Unconfirmed()
            is StreamEnd.Refused -> RpcFailed("git.runStackedAction", end.failure)
          })
        }
      })
      try {
        var result: GitResult? = null
        for (r in chunks) {
          currentCoroutineContext().ensureActive()
          if (!valid(READ)) throw Unconfirmed()
          r.beginArray()
          while (r.nextElement()) {
            result = GitCodec.event(r, id, action, op) { label -> model.update { it.copy(progress = label) } } ?: result
          }
          r.expectEnd()
          stream.caughtUp()
          stream.ack()
        }
        return result ?: throw Unconfirmed()
      } finally {
        stream.cancel()
        chunks.cancel()
      }
    }
  }
}
