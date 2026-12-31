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
    val store = GitStore(workspace, null, sessions) { true }

    suspend fun connect() {
      sessions.value = WireSession.open(socket, "ws://host", emptyList(), scope.backgroundScope, { scope.testScheduler.currentTime })
      scope.runCurrent()
    }

    fun show(target: GitStore = store) = scope.backgroundScope.launch { target.observe() }.also {
      scope.runCurrent()
      socket.answer("vcs.refreshStatus", status)
      socket.answer("vcs.listRefs", refs)
      scope.runCurrent()
    }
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
    store.submit(GitAction.Checkout(store.state.value.branches.last()), "topic")
    assertContains(socket.last("vcs.switchRef"), """"refName":"origin/wip"""")
    socket.answer("vcs.switchRef", """{"refName":"wip"}""")
    runCurrent()
    val update = socket.last("orchestration.dispatchCommand")
    assertContains(update, """"branch":"wip"""")
    assertContains(update, """"expectedWorktreePath":null""")
    socket.answer("orchestration.dispatchCommand", """{"sequence":12}""")
    runCurrent()
    assertEquals(GitOperation.Checkout, store.state.value.result?.operation)
    assertEquals(2, socket.calls("vcs.refreshStatus").size)
    observer.cancelAndJoin()
    assertNull(store.state.value.status)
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
    store.submit(GitAction.Commit("  fix \"it\"\nnow ", true), "topic")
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
    val other = GitStore(workspace.copy(thread = ThreadId("other")), null, host.sessions) { true }
    host.show(other)
    val socket = host.socket
    host.store.submit(GitAction.Push, "topic")
    other.submit(GitAction.Pull, "topic")
    assertTrue(socket.calls("vcs.pull").isEmpty())
    assertNotNull(other.state.value.error)
    first.cancelAndJoin()
    assertContains(socket.frames.last(), "Interrupt")
    other.submit(GitAction.Pull, "topic")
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
    store.submit(GitAction.Commit("fix", true), "topic")
    host.socket.chunk("commit_push", """"kind":"action_failed","phase":"push","message":"Remote rejected push"""")
    runCurrent()
    assertEquals("Remote rejected push", store.state.value.error)
    assertNull(store.state.value.busy)
    assertEquals(2, host.socket.calls("vcs.refreshStatus").size)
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
    host.store.submit(GitAction.Create("feature/one"), "topic")
    assertContains(host.socket.last("vcs.createRef"), """"refName":"feature/one","switchRef":true""")
  }
}
