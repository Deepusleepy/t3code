package dev.deepu.fast.core.git

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class GitStoreTest {
  private val workspace = Workspace(EnvironmentId("host"), ThreadId("chat"), "/repo")
  private val status = """{"isRepo":true,"refName":"topic","isDefaultRef":false,"hasUpstream":true,"aheadCount":2,"behindCount":1,"hasWorkingTreeChanges":true,"workingTree":{"files":[{"path":"a"},{"path":"b"}],"rootPath":"/repo"}}"""
  private val refs = """{"refs":[{"name":"topic","current":true,"worktreePath":"/repo"},{"name":"origin/wip","isRemote":true,"current":false,"worktreePath":null}],"nextCursor":2}"""

  private class Socket : WireSocketFactory, WireSocket {
    lateinit var listener: WireListener
    val frames = mutableListOf<String>()
    fun calls(tag: String) = frames.filter { "\"tag\":\"$tag\"" in it }
    fun last(tag: String) = calls(tag).last()
    fun id(tag: String) = last(tag).substringAfter("\"id\":\"").substringBefore('"')

    override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
      this.listener = listener
      listener.onOpen()
      return this
    }

    override fun send(text: String) = frames.add(text)
    override fun close() = listener.onClosed(null, null)
    override fun cancel() = close()

    fun answer(tag: String, value: String) {
      listener.onMessage("""{"_tag":"Exit","requestId":"${id(tag)}","exit":{"_tag":"Success","value":$value}}""")
    }

    fun chunk(action: String, fields: String) {
      val tag = "git.runStackedAction"
      val actionId = last(tag).substringAfter("\"actionId\":\"").substringBefore('"')
      listener.onMessage("""{"_tag":"Chunk","requestId":"${id(tag)}","values":[{"cwd":"/repo","actionId":"$actionId","action":"$action",$fields}]}""")
    }
  }

  private inner class Host(val scope: TestScope) {
    val socket = Socket()
    val sessions = MutableStateFlow<SessionPort?>(null)
    var savedBranch: String? = "topic"
    val blocker = MutableStateFlow<String?>(null)
    val store = storeFor(workspace) { savedBranch }

    fun storeFor(target: Workspace, branch: () -> String? = { "topic" }) =
      GitStore(target, null, sessions, branch, worktreeBlocker = { blocker.value }, runUpdates = blocker) { true }

    suspend fun connect() {
      sessions.value = WireSession.open(socket, "ws://host", emptyList(), scope.backgroundScope, { scope.testScheduler.currentTime })
      scope.runCurrent()
    }

    fun submit(action: GitAction, target: GitStore = store, latest: String = status) {
      target.submit(action, "topic")
      socket.answer("vcs.refreshStatus", latest)
      scope.runCurrent()
    }

    fun show(target: GitStore = store, page: String = refs) = scope.backgroundScope.launch { target.observe() }.also {
      scope.runCurrent()
      socket.answer("vcs.refreshStatus", status)
      socket.answer("vcs.listRefs", page)
      scope.runCurrent()
    }
  }

  @Test fun worktreeUsesProjectRootAndKeepsTheHostActiveTurnGuardWhenLinking() = runTest {
    val host = Host(this)
    host.connect()
    val store = GitStore(workspace, "/repo", host.sessions, { "saved" }, { "/project" }) { true }
    host.show(store)
    host.submit(GitAction.CreateWorktree("feature/test"), store)
    val create = host.socket.last("vcs.createWorktree")
    assertContains(create, """"cwd":"/project","refName":"topic","newRefName":"feature/test","path":null""")
    host.socket.answer("vcs.createWorktree", """{"worktree":{"path":"/trees/new","refName":"actual"}}""")
    runCurrent()
    val update = host.socket.last("orchestration.dispatchCommand")
    assertContains(update, """"threadId":"chat","expectedBranch":"saved"""")
    assertFalse("expectedWorktreePath" in update)
    assertContains(update, """"worktreePath":"/trees/new","branch":"actual"""")
    host.socket.answer("orchestration.dispatchCommand", """{"sequence":12}""")
    runCurrent()
    assertEquals(GitOperation.CreateWorktree, store.state.value.result?.operation)
    assertNull(store.state.value.unlinked)
  }

  @Test fun activeRunBlocksCreationAtSubmissionAndAfterStatusRefresh() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    val action = GitAction.CreateWorktree("feature")
    host.blocker.value = ACTIVE_RUN
    host.store.submit(action, "topic")
    assertEquals(ACTIVE_RUN, host.store.state.value.error)
    assertNull(host.store.state.value.busy)
    runCurrent()
    assertEquals(ACTIVE_RUN, host.store.state.value.worktreeBlocker)
    host.blocker.value = null
    runCurrent()
    host.store.submit(action, "topic")
    host.blocker.value = ACTIVE_RUN
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertEquals(ACTIVE_RUN, host.store.state.value.error)
    assertTrue(host.socket.calls("vcs.createWorktree").isEmpty())
    assertTrue(host.socket.calls("orchestration.dispatchCommand").isEmpty())
  }

  @Test fun runStartingDuringCreationBlocksLinkAndRetryUntilIdle() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    host.submit(GitAction.CreateWorktree("feature"))
    host.blocker.value = ACTIVE_RUN
    host.socket.answer("vcs.createWorktree", """{"worktree":{"path":"/trees/feature","refName":"feature"}}""")
    runCurrent()
    val tag = "orchestration.dispatchCommand"
    assertEquals("/trees/feature", host.store.state.value.unlinked?.path)
    assertEquals(ACTIVE_RUN, host.store.state.value.error)
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    host.store.submit(GitAction.RetryLink, "topic")
    assertNull(host.store.state.value.busy)
    assertEquals(ACTIVE_RUN, host.store.state.value.error)
    host.blocker.value = null
    runCurrent()
    host.store.submit(GitAction.RetryLink, "topic")
    host.blocker.value = ACTIVE_RUN
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertTrue(host.socket.calls(tag).isEmpty())
    assertEquals("/trees/feature", host.store.state.value.unlinked?.path)
    host.blocker.value = null
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertNull(host.store.state.value.worktreeBlocker)
    assertNull(host.store.state.value.error)
    host.submit(GitAction.RetryLink)
    assertEquals(1, host.socket.calls("vcs.createWorktree").size)
    assertEquals(1, host.socket.calls(tag).size)
    assertFalse("expectedWorktreePath" in host.socket.last(tag))
    host.socket.answer(tag, """{"sequence":15}""")
    runCurrent()
    assertNull(host.store.state.value.unlinked)
  }

  @Test fun failedLinkSurvivesReopeningAndRetriesWithFreshIdAndOriginalGuards() = runTest {
    val host = Host(this)
    host.connect()
    val observer = host.show()
    host.submit(GitAction.CreateWorktree("feature"))
    val socket = host.socket
    socket.answer("vcs.createWorktree", """{"worktree":{"path":"/trees/feature","refName":"feature"}}""")
    runCurrent()
    val tag = "orchestration.dispatchCommand"
    val command = socket.last(tag).substringAfter("commandId")
    socket.listener.onMessage("""{"_tag":"Exit","requestId":"${socket.id(tag)}","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"detail":"Access denied"}}]}}""")
    runCurrent()
    assertNotNull(host.store.state.value.error)
    assertEquals("/trees/feature", host.store.state.value.unlinked?.path)
    observer.cancelAndJoin()
    val reopened = host.storeFor(workspace) { "concurrent" }
    host.show(reopened)
    assertEquals("feature", reopened.state.value.unlinked?.branch)
    reopened.submit(GitAction.CreateWorktree("duplicate"), "topic")
    assertNull(reopened.state.value.busy)
    host.submit(GitAction.RetryLink, reopened)
    assertEquals(1, socket.calls("vcs.createWorktree").size)
    assertEquals(2, socket.calls(tag).size)
    val retry = socket.last(tag).substringAfter("commandId")
    assertNotEquals(command.substringBefore(','), retry.substringBefore(','))
    assertEquals(command.substringAfter(','), retry.substringAfter(','))
    socket.answer(tag, """{"sequence":13}""")
    runCurrent()
    assertNull(reopened.state.value.unlinked)
    assertEquals(GitOperation.LinkWorktree, reopened.state.value.result?.operation)
  }

  @Test fun interruptedLinkReusesItsCommandIdAcrossReconnect() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    host.submit(GitAction.CreateWorktree("feature"))
    val socket = host.socket
    socket.answer("vcs.createWorktree", """{"worktree":{"path":"/trees/feature","refName":"feature"}}""")
    runCurrent()
    val tag = "orchestration.dispatchCommand"
    val command = socket.last(tag).substringAfter("commandId")
    host.sessions.value = null
    runCurrent()
    host.connect()
    socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertEquals("/trees/feature", host.store.state.value.unlinked?.path)
    host.submit(GitAction.RetryLink)
    assertEquals(1, socket.calls("vcs.createWorktree").size)
    assertEquals(2, socket.calls(tag).size)
    assertEquals(command, socket.last(tag).substringAfter("commandId"))
    socket.answer(tag, """{"sequence":14}""")
    runCurrent()
    assertNull(host.store.state.value.unlinked)
  }

  @Test fun losingOperateAfterCreationKeepsThePathUntilExplicitDismissal() = runTest {
    val host = Host(this)
    host.connect()
    var operate = true
    val store = GitStore(workspace, null, host.sessions, { "topic" }) { it != "orchestration:operate" || operate }
    host.show(store)
    host.submit(GitAction.CreateWorktree("feature"), store)
    operate = false
    host.socket.answer("vcs.createWorktree", """{"worktree":{"path":"/trees/feature","refName":"feature"}}""")
    runCurrent()
    assertTrue(host.socket.calls("orchestration.dispatchCommand").isEmpty())
    val target = assertNotNull(store.state.value.unlinked)
    assertEquals("/trees/feature", target.path)
    store.dismissLink(target)
    assertNull(store.state.value.unlinked)
    assertTrue(host.socket.calls("vcs.removeWorktree").isEmpty())
  }

  @Test fun invalidNamesAndRevokedPermissionsCannotCreateWorktrees() = runTest {
    val host = Host(this)
    host.connect()
    var revoked = ""
    val store = GitStore(workspace, null, host.sessions, { "topic" }) { it != revoked }
    host.show(store)
    for (name in listOf("", "topic", "-option", "../foo", "a.lock", "x y")) {
      store.submit(GitAction.CreateWorktree(name), "topic")
      assertNull(store.state.value.busy)
    }
    store.submit(GitAction.CreateWorktree("feature"), "topic")
    revoked = "orchestration:operate"
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertNotNull(store.state.value.error)
    assertTrue(host.socket.calls("vcs.createWorktree").isEmpty())
    assertTrue(host.socket.calls("orchestration.dispatchCommand").isEmpty())
  }

  @Test
  fun switchingGuardsTheSavedBranchAndInvalidatesOtherThreadsOnTheSameCheckout() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    val other = host.storeFor(workspace.copy(thread = ThreadId("other")))
    host.show(other)
    host.savedBranch = "saved"
    host.submit(GitAction.Checkout(host.store.state.value.branches.last()))
    host.savedBranch = "concurrent"
    host.socket.answer("vcs.switchRef", """{"refName":"wip"}""")
    runCurrent()
    val update = host.socket.last("orchestration.dispatchCommand")
    assertContains(update, """"threadId":"chat"""")
    assertContains(update, """"expectedBranch":"saved"""")
    assertContains(update, """"branch":"wip"""")
    host.socket.answer("orchestration.dispatchCommand", """{"sequence":12}""")
    runCurrent()
    other.submit(GitAction.Pull, "topic")
    assertTrue(host.socket.calls("vcs.pull").isEmpty())
    assertTrue(other.state.value.refreshing)
  }

  @Test
  fun externalBranchChangeBlocksPullAndCreateBeforeDispatch() = runTest {
    val host = Host(this)
    host.connect()
    for (action in listOf(GitAction.Pull, GitAction.Create("feature"))) {
      val observer = host.show()
      host.submit(action, latest = status.replace("topic", "other"))
      assertTrue(host.socket.calls("vcs.pull").isEmpty())
      assertTrue(host.socket.calls("vcs.createRef").isEmpty())
      assertContains(assertNotNull(host.store.state.value.error), "branch changed")
      observer.cancelAndJoin()
    }
  }

  @Test
  fun closingDuringPushPreservesTheSheetAndWarnsOnReopen() = runTest {
    val host = Host(this)
    host.connect()
    val observer = host.show()
    host.submit(GitAction.Push)
    observer.cancelAndJoin()
    val unrelated = host.storeFor(workspace.copy(environment = EnvironmentId("other")))
    host.show(unrelated)
    assertNull(unrelated.state.value.error)
    val reopened = host.storeFor(workspace)
    host.show(reopened)
    assertContains(assertNotNull(reopened.state.value.error), "did not confirm")
    assertEquals("topic", host.store.state.value.status?.branch)
    assertEquals(1, host.socket.calls("git.runStackedAction").size)
    host.submit(GitAction.Pull, target = reopened)
    host.socket.answer("vcs.pull", """{"status":"skipped_up_to_date"}""")
    runCurrent()
    host.show(host.store)
    assertNull(host.store.state.value.error)
  }

  @Test
  fun firstPageKeepsOnlyOneRowPerRemoteAndName() = runTest {
    val host = Host(this)
    host.connect()
    val ref = """"name":"topic","current":false,"worktreePath":null"""
    host.show(page = """{"refs":[{$ref},{$ref},{"isRemote":true,$ref}]}""")
    assertEquals(listOf(false, true), host.store.state.value.branches.map { it.remote })
  }

  @Test
  fun userSearchCancelsOldPageAndSwitchRecordsTheActualLocalName() = runTest {
    val host = Host(this)
    host.connect()
    val store = host.store
    val socket = host.socket
    assertTrue(socket.calls("vcs.refreshStatus").isEmpty())
    val observer = host.show()
    val snapshot = assertNotNull(store.state.value.status)
    assertEquals(2, snapshot.changedFiles)
    assertNull(snapshot.stagedFiles)
    assertEquals(2, snapshot.ahead)
    assertEquals(1, snapshot.behind)
    assertTrue(store.state.value.branches.last().remote)
    store.more()
    runCurrent()
    assertContains(socket.last("vcs.listRefs"), """"cursor":2""")
    val old = socket.id("vcs.listRefs")
    store.search("wip")
    advanceTimeBy(181)
    runCurrent()
    assertTrue(socket.frames.any { "Interrupt" in it && old in it })
    assertContains(socket.last("vcs.listRefs"), """"query":"wip"""")
    assertFalse("cursor" in socket.last("vcs.listRefs"))
    socket.answer("vcs.listRefs", refs)
    runCurrent()
    host.submit(GitAction.Checkout(store.state.value.branches.last()))
    assertContains(socket.last("vcs.switchRef"), """"refName":"origin/wip"""")
    socket.answer("vcs.switchRef", """{"refName":"wip"}""")
    runCurrent()
    val update = socket.last("orchestration.dispatchCommand")
    assertContains(update, """"branch":"wip"""")
    assertContains(update, """"expectedWorktreePath":null""")
    assertContains(update, """"expectedBranch":"topic"""")
    socket.answer("orchestration.dispatchCommand", """{"sequence":12}""")
    runCurrent()
    assertEquals(GitOperation.Checkout, store.state.value.result?.operation)
    assertEquals(3, socket.calls("vcs.refreshStatus").size)
    observer.cancelAndJoin()
    assertEquals(snapshot, store.state.value.status)
  }

  @Test
  fun commitsAreBranchBoundAndOnlySucceedAfterTheMatchingTerminalEvent() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    val store = host.store
    val socket = host.socket
    val tag = "git.runStackedAction"
    for (message in listOf("  ", "a".repeat(10001), "a\u0000")) store.submit(GitAction.Commit(message), "topic")
    store.submit(GitAction.Push, "old")
    assertTrue(socket.calls(tag).isEmpty())
    host.submit(GitAction.Commit("  fix \"it\"\nnow ", true))
    assertContains(socket.last(tag), """"action":"commit_push","expectedBranch":"topic","threadId":"chat","commitMessage":"fix \"it\"\nnow"""")
    socket.chunk("commit_push", """"kind":"phase_started","label":"Pushing","phase":"push"""")
    runCurrent()
    assertEquals("Pushing", store.state.value.progress)
    socket.chunk("commit_push", """"kind":"action_finished","result":{"toast":{"title":"Pushed","description":"Two changes"}}""")
    runCurrent()
    assertEquals(2, socket.frames.count { "\"Ack\"" in it })
    assertNull(store.state.value.result)
    socket.answer(tag, "null")
    runCurrent()
    assertEquals("Pushed\nTwo changes", store.state.value.result?.message)
    assertNull(store.state.value.busy)
  }

  @Test
  fun sharedCheckoutRefusesOverlappingWritesAndReleasesOnCancellationWithoutReplay() = runTest {
    val host = Host(this)
    host.connect()
    val first = host.show()
    val other = host.storeFor(workspace.copy(thread = ThreadId("other")))
    host.show(other)
    val socket = host.socket
    host.submit(GitAction.Push)
    other.submit(GitAction.Pull, "topic")
    assertTrue(socket.calls("vcs.pull").isEmpty())
    assertNotNull(other.state.value.error)
    first.cancelAndJoin()
    val push = socket.id("git.runStackedAction")
    assertTrue(socket.frames.any { "Interrupt" in it && """"requestId":"$push"""" in it })
    socket.answer("vcs.refreshStatus", status)
    runCurrent()
    assertContains(assertNotNull(other.state.value.error), "did not confirm")
    host.submit(GitAction.Pull, target = other)
    socket.answer("vcs.pull", """{"status":"skipped_up_to_date","refName":"topic","upstreamRef":"origin/topic"}""")
    runCurrent()
    assertEquals("Already up to date", other.state.value.result?.message)
    host.sessions.value = null
    runCurrent()
    host.connect()
    assertEquals(1, socket.calls("git.runStackedAction").size)
    assertEquals(1, socket.calls("vcs.pull").size)
  }

  @Test
  fun failedPushRefreshesPartialCommitsAndShowsServerDetail() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    val store = host.store
    host.submit(GitAction.Commit("fix", true))
    host.socket.chunk("commit_push", """"kind":"action_failed","phase":"push","message":"Remote rejected push"""")
    runCurrent()
    assertEquals("Remote rejected push", store.state.value.error)
    assertNull(store.state.value.busy)
    assertEquals(3, host.socket.calls("vcs.refreshStatus").size)
    val id = host.socket.id("vcs.refreshStatus")
    host.socket.listener.onMessage("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"GitCommandError","detail":"Access denied"}}]}}""")
    runCurrent()
    assertEquals("Access denied", store.state.value.statusError)
    assertFalse(store.state.value.ready)
  }

  @Test
  fun omittedFilesDoNotMasqueradeAsCleanAndCreateSwitchesInOneCall() = runTest {
    val summary = status.replaceAfter("\"workingTree\":", """{"files":[],"filesOmitted":true,"fileCount":72}}""")
    assertEquals(72, GitCodec.status(JsonReader(summary)).changedFiles)
    val host = Host(this)
    host.connect()
    host.show()
    for (name in listOf("-bad", "refs/../bad", "bad.lock", "bad name")) host.store.submit(GitAction.Create(name), "topic")
    assertTrue(host.socket.calls("vcs.createRef").isEmpty())
    host.store.search("feature")
    host.savedBranch = null
    host.submit(GitAction.Create("feature/one"))
    assertContains(host.socket.last("vcs.createRef"), """"refName":"feature/one","switchRef":true""")
    host.socket.answer("vcs.createRef", """{"refName":"feature/one"}""")
    runCurrent()
    val update = host.socket.last("orchestration.dispatchCommand")
    assertContains(update, """"expectedBranch":null""")
    assertContains(update, """"branch":"feature/one"""")
    host.socket.answer("orchestration.dispatchCommand", """{"sequence":13}""")
    runCurrent()
    assertEquals("", host.store.state.value.query)
    assertContains(host.socket.last("vcs.listRefs"), """"refresh":true""")
    assertFalse("query" in host.socket.last("vcs.listRefs"))
  }

  @Test fun reopeningAndRecreatingTheStoreOnReconnectKeepsTheReviewedCommit() = runTest {
    val host = Host(this)
    val target = workspace.copy(thread = ThreadId("reconnect"))
    host.connect()
    val first = host.storeFor(target)
    val sheet = host.show(first)
    val draft = GitDraft("Only b", setOf("a"))
    val tree = assertNotNull(first.state.value.status)
    first.editDraft(tree) { it.copy(excluded = setOf("a")) }
    first.editDraft(tree) { it.copy(message = "Only b") }
    sheet.cancelAndJoin()

    val reopened = host.storeFor(target)
    val observer = host.show(reopened)
    assertEquals(draft, reopened.state.value.draft)
    host.sessions.value = null
    runCurrent()
    observer.cancelAndJoin()
    host.connect()
    val other = host.storeFor(target.copy(environment = EnvironmentId("other")))
    host.show(other).cancelAndJoin()
    assertEquals(GitDraft(), other.state.value.draft)

    val connected = host.storeFor(target)
    host.show(connected)
    val state = connected.state.value
    assertEquals(draft, state.draft)
    connected.submit(GitAction.Commit("All"), "topic")
    assertContains(assertNotNull(connected.state.value.error), "Review")
    val paths = state.draft.paths(assertNotNull(state.status).files)
    host.submit(GitAction.Commit(state.draft.message, paths = paths), connected)
    val tag = "git.runStackedAction"
    val frame = host.socket.calls(tag).single()
    assertContains(frame, """"filePaths":["b"]""")
    assertContains(frame, """"commitMessage":"Only b"""")
    host.socket.chunk("commit", """"kind":"action_finished","result":{"toast":{"title":"Committed"}}""")
    host.socket.answer(tag, "null")
    runCurrent()
    assertEquals(draft.copy(message = ""), connected.state.value.draft)
  }

  @Test fun dirtyStatusWithoutAFileListRejectsImplicitStagingBeforeDispatch() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    host.store.refresh()
    runCurrent()
    host.socket.answer("vcs.refreshStatus", status.replace(""""files":""", """"filesOmitted":true,"files":"""))
    runCurrent()
    host.store.submit(GitAction.Commit(null), "topic")
    assertContains(assertNotNull(host.store.state.value.error), "Review")
    assertEquals(2, host.socket.calls("vcs.refreshStatus").size)
    assertTrue(host.socket.calls("git.runStackedAction").isEmpty())
  }

  @Test fun selectedFilesUseLiteralPathsAndOmitMessageForHostGeneration() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    assertEquals(listOf("a", "b"), host.store.state.value.status?.files)
    host.submit(GitAction.Commit(null, paths = setOf("b")))
    val frame = host.socket.last("git.runStackedAction")
    assertContains(frame, """"filePaths":["b"]""")
    assertContains(frame, """"expectedBranch":"topic"""")
    assertFalse("commitMessage" in frame)
  }

  @Test fun emptyOrStaleSelectionAndNewProtectionNeverFallBackToCommittingEverything() = runTest {
    val host = Host(this)
    host.connect()
    host.show()
    for (paths in listOf(emptySet(), setOf("../outside"), setOf("gone"))) {
      host.store.submit(GitAction.Commit("fix", paths = paths), "topic")
    }
    assertEquals(1, host.socket.calls("vcs.refreshStatus").size)
    host.submit(GitAction.Commit("fix", paths = setOf("a")), latest = status.replace("\"a\"", "\"c\""))
    assertTrue(host.socket.calls("git.runStackedAction").isEmpty())
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    host.submit(GitAction.Commit("fix"), latest = status.replace("\"a\"", "\"c\""))
    assertTrue(host.socket.calls("git.runStackedAction").isEmpty())
    host.socket.answer("vcs.refreshStatus", status)
    runCurrent()
    host.submit(GitAction.Push, latest = status.replace("\"isRepo\":true", "\"isRepo\":true,\"isProtectedRef\":true"))
    assertTrue(host.socket.calls("git.runStackedAction").isEmpty())
  }
}
