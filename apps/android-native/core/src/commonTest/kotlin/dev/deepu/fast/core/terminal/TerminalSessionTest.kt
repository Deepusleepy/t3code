package dev.deepu.fast.core.terminal

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionTest {
  private val key = TerminalKey(ThreadId("t"))
  private val ids = """"threadId":"t","terminalId":"term-1""""
  private val fields = """$ids,"cwd":" /a ","worktreePath":" /b ","label":"sh","updatedAt":"now","status":"running","pid":42,"exitCode":null,"exitSignal":null"""
  private val launch = TerminalLaunch(" /a ", " /b ", TerminalSize(10, 3), mapOf("USER_KEY" to "a\"b"), restartIfNotRunning = true)

  private fun snapshot(history: String, sequence: Long, generation: String = "g", extra: String = "") =
    """{"type":"snapshot","snapshot":{$fields,"history":${JsonWriter.quote(history)},"sessionGeneration":"$generation","sequence":$sequence,"supportsConditionalWrites":true$extra}}"""

  private fun output(data: String, sequence: Long) = """{"type":"output",$ids,"sequence":$sequence,"data":${JsonWriter.quote(data)}}"""

  private class Socket : WireSocket, WireSocketFactory {
    private lateinit var listener: WireListener
    val frames = mutableListOf<JsonObject>()
    val requests get() = frames.filter { it.field("_tag") == "Request" }
    val payload get() = requests.last().getValue("payload").jsonObject
    val tag get() = requests.last().field("tag")
    val credits get() = frames.count { it.field("_tag") == "Ack" }

    override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
      this.listener = listener
      listener.onOpen()
      return this
    }

    override fun send(text: String): Boolean {
      frames += Json.parseToJsonElement(text).jsonObject
      return true
    }

    fun chunk(vararg events: String) {
      val id = requests.last { it.field("tag") in listOf("terminal.attach", "terminal.observe", "subscribeTerminalMetadata") }.field("id")
      listener.onMessage("""{"_tag":"Chunk","requestId":"$id","values":[${events.joinToString(",")}]}""")
    }

    fun reply(value: String = "null", failed: Boolean = false) {
      val exit = if (failed) """{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"TerminalWriteError"}}]}"""
      else """{"_tag":"Success","value":$value}"""
      listener.onMessage("""{"_tag":"Exit","requestId":"${requests.last().field("id")}","exit":$exit}""")
    }

    override fun close() = listener.onClosed(null, null)
    override fun cancel() = close()
  }

  private class Fixture(val scope: TestScope) {
    val sessions = MutableStateFlow<SessionPort?>(null)
    val host = TerminalHost(sessions, StandardTestDispatcher(scope.testScheduler))

    suspend fun connect(window: Int = 1): Socket {
      val socket = Socket()
      sessions.value = WireSession.open(socket, "ws://host", emptyList(), scope.backgroundScope, { scope.testScheduler.currentTime }, ackWindow = window)
      scope.runCurrent()
      return socket
    }
  }

  @Test
  fun unfinishedAndCancelledHandshakesCannotAuthorizeATerminal() = runTest {
    val f = Fixture(this)
    f.connect()
    val port = object : SessionPort by checkNotNull(f.sessions.value) {
      override val info = CompletableDeferred<ServerInfo>()
    }
    f.sessions.value = port
    val host = f.host.confirmed(MutableStateFlow(null))
    assertFalse(host.current(port))
    port.info.cancel()
    assertFalse(host.current(port))
  }

  @Test
  fun withdrawnSessionApprovalBlocksWritesBeforeTheCollectorRuns() = runTest {
    val f = Fixture(this)
    val socket = f.connect()
    val server = ServerInfo("host", null, false, false, null)
    f.sessions.value = object : SessionPort by checkNotNull(f.sessions.value) {
      override val info = CompletableDeferred(server)
    }
    val approval = MutableStateFlow<SessionIdentity?>(server.identity)
    val terminal = f.host.confirmed(approval).attach(backgroundScope, key, launch)
    runCurrent()
    socket.chunk(snapshot("ready", 1))
    runCurrent()
    assertTrue(terminal.state.value.connected)
    approval.value = null
    assertFailsWith<IllegalStateException> { terminal.write("unsafe") }
    runCurrent()
    assertFalse(terminal.state.value.connected)
    assertEquals("ready", terminal.state.value.screen[0].text().trimEnd())
    approval.value = server.identity
    runCurrent()
    assertFailsWith<IllegalStateException> { terminal.write("early") }
    assertTrue(socket.requests.none { it.field("tag") == "terminal.write" })
  }

  @Test
  fun unansweredLaunchIsNeverReplayedAndReconnectResumesOnlyConsumedOutput() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key, launch)
    val first = f.connect()
    assertEquals("terminal.attach", first.tag)
    assertEquals(" /a ", first.payload.field("cwd"))
    assertEquals(" /b ", first.payload.field("worktreePath"))
    assertEquals("a\"b", first.payload.getValue("env").jsonObject.field("USER_KEY"))
    first.close()
    val second = f.connect()
    assertEquals("true", second.payload.field("resume"))
    assertNull(second.payload["cwd"])
    assertNull(second.payload["env"])
    assertNull(second.payload["restartIfNotRunning"])
    second.chunk(snapshot("A", 3), output("B", 4), output("B", 4))
    assertEquals(0, second.credits)
    runCurrent()
    assertEquals(1, second.credits)
    assertEquals("AB", terminal.state.value.screen[0].text().trimEnd())
    second.chunk("""{"type":"activity",$ids,"sequence":8,"label":"vim","hasRunningSubprocess":true,"cols":20,"rows":4}""")
    runCurrent()
    assertEquals(2, second.credits)
    assertEquals(TerminalSize(20, 4), terminal.state.value.screen.size)
    second.close()
    runCurrent()
    assertFalse(terminal.state.value.connected)
    assertFailsWith<IllegalStateException> { terminal.write("never replay") }
    val third = f.connect()
    assertEquals("true", third.payload.field("resume"))
    assertEquals("4", third.payload.field("afterSequence"))
    assertEquals("g", third.payload.field("sessionGeneration"))
    third.chunk(snapshot("C", 5, extra = ""","incremental":true"""), output("C", 5), output("D", 6))
    runCurrent()
    assertEquals("ABCD", terminal.state.value.screen[0].text().trimEnd())
    third.chunk(snapshot("fresh", 1, "new"))
    runCurrent()
    assertEquals("fresh", terminal.state.value.screen[0].text().trimEnd())
    terminal.detach()
    runCurrent()
    assertEquals("Interrupt", third.frames.last().field("_tag"))
  }

  @Test
  fun observersSkipTruncatedSequencesAndNeverAcquireWriteAccess() = runTest {
    val f = Fixture(this)
    val terminal = f.host.observe(backgroundScope, key)
    val socket = f.connect()
    assertEquals("terminal.observe", socket.tag)
    assertNull(socket.payload["cwd"])
    socket.chunk(snapshot("X", 2, extra = ""","historySequenceState":6"""), output("title\u001b", 3), output("\\Y", 4))
    runCurrent()
    assertEquals("XY", terminal.state.value.screen[0].text().trimEnd())
    assertFailsWith<IllegalStateException> { terminal.resize(10, 5) }
    assertFailsWith<IllegalStateException> { terminal.write("x") }
    assertFailsWith<IllegalStateException> { terminal.close() }
    socket.chunk("""{"type":"cleared",$ids,"pendingControlSequence":"\u001b[3"}""", output("1mR", 5))
    runCurrent()
    assertEquals("R", terminal.state.value.screen[0].text().trimEnd())
    assertEquals(TerminalStyle.INDEXED + 1, terminal.state.value.screen[0].foreground(0))
    val next = f.connect()
    assertNull(next.payload["resume"])
    assertNull(next.payload["afterSequence"])
    next.chunk(snapshot("again", 1), """{"type":"exited",$ids,"exitCode":7,"exitSignal":null}""")
    runCurrent()
    assertEquals(7, terminal.state.value.summary?.exitCode)
    next.chunk("""{"type":"closed",$ids}""")
    runCurrent()
    assertEquals(TerminalStatus.Closed, terminal.state.value.summary?.status)
    assertFalse(terminal.state.value.connected)
    assertEquals(2, next.credits)
    assertTrue(f.connect().requests.none { it.field("tag") == "terminal.observe" })
  }

  @Test
  fun writeBindsToPidSplitsOutsideSurrogatesAndAbortsFailedPaste() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("", 0))
    runCurrent()
    val input = async { terminal.write("a".repeat(65535) + "😃b") }
    runCurrent()
    assertEquals("terminal.write", socket.tag)
    assertEquals("42", socket.payload.field("expectedPid"))
    assertEquals(65535, socket.payload.field("data").length)
    assertEquals("start", socket.payload.field("plainWrite"))
    socket.reply()
    runCurrent()
    assertEquals("😃b", socket.payload.field("data"))
    assertEquals("end", socket.payload.field("plainWrite"))
    socket.reply()
    input.await()
    socket.chunk(output("\u001b[?2004h", 1))
    runCurrent()
    val paste = async { assertFailsWith<RpcFailed> { terminal.paste("a\r\n\u001b" + "x".repeat(140000)) } }
    runCurrent()
    assertEquals("start", socket.payload.field("bracketedPaste"))
    assertTrue(socket.payload.field("data").startsWith("\u001b[200~a\r "))
    socket.reply()
    runCurrent()
    assertEquals("continue", socket.payload.field("bracketedPaste"))
    socket.reply(failed = true)
    runCurrent()
    assertEquals("abort", socket.payload.field("bracketedPaste"))
    assertEquals("\u001b[201~", socket.payload.field("data"))
    socket.reply()
    paste.await()
  }

  @Test
  fun interruptedWriteDoesNotFollowTheSessionToAnotherSocket() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val first = f.connect()
    first.chunk(snapshot("original", 1))
    runCurrent()
    val writing = async { runCatching { terminal.write("x".repeat(70000)) } }
    runCurrent()
    assertEquals("start", first.payload.field("plainWrite"))
    val replacement = f.connect()
    replacement.chunk(snapshot("replacement", 1, "new"))
    runCurrent()
    first.reply()
    assertTrue(writing.await().isFailure)
    assertTrue(replacement.requests.none { it.field("tag") == "terminal.write" })
    assertEquals("replacement", terminal.state.value.screen[0].text().trimEnd())
  }

  @Test
  fun overlappingPasteAndWriteAllDeliverWithoutDeadlock() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("ready", 1))
    runCurrent()
    val first = async { terminal.write("a") }
    runCurrent()
    val pasted = async { terminal.paste("hello") }
    val trailing = async { terminal.write("b") }
    runCurrent()
    assertEquals("a", socket.payload.field("data"))
    socket.reply()
    runCurrent()
    assertTrue(socket.payload.field("data").contains("hello"))
    socket.reply()
    runCurrent()
    assertEquals("b", socket.payload.field("data"))
    socket.reply()
    first.await()
    pasted.await()
    trailing.await()
  }

  @Test
  fun openResizeClearCloseAndStopUseHostContracts() = runTest {
    val f = Fixture(this)
    val socket = f.connect()
    val opening = async { f.host.open(key, launch) }
    runCurrent()
    assertEquals("terminal.open", socket.tag)
    assertEquals(" /a ", socket.payload.field("cwd"))
    assertNull(socket.payload["restartIfNotRunning"])
    socket.reply("""{$fields,"history":"ok"}""")
    assertEquals(" /b ", opening.await().summary.worktreePath)
    val terminal = f.host.attach(backgroundScope, key, launch)
    runCurrent()
    socket.chunk(snapshot("abc", 1))
    runCurrent()
    val resize = async { terminal.resize(-1, 900) }
    runCurrent()
    assertEquals("terminal.resize", socket.tag)
    assertEquals("1", socket.payload.field("cols"))
    assertEquals("500", socket.payload.field("rows"))
    socket.reply()
    resize.await()
    assertEquals(TerminalSize(1, 500), terminal.state.value.screen.size)
    val clear = async { terminal.clear() }
    runCurrent()
    assertEquals("terminal.clear", socket.tag)
    socket.reply()
    clear.await()
    val close = async { terminal.close(deleteHistory = true) }
    runCurrent()
    assertEquals("terminal.close", socket.tag)
    assertEquals("true", socket.payload.field("deleteHistory"))
    socket.reply()
    close.await()
    assertEquals(TerminalStatus.Closed, terminal.state.value.summary?.status)
    val stop = async { f.host.stopDevServer(100, 5173) }
    runCurrent()
    assertEquals("preview.stopLocalServer", socket.tag)
    assertEquals("5173", socket.payload.field("port"))
    assertEquals("100", socket.payload.field("pid"))
    socket.reply()
    stop.await()
  }

  @Test
  fun metadataUpdatesReplaceOnlyMatchingThreadAndReconnectResetsList() = runTest {
    val f = Fixture(this)
    val lists = mutableListOf<TerminalList>()
    backgroundScope.launch { f.host.list().toList(lists) }
    val socket = f.connect()
    assertEquals("subscribeTerminalMetadata", socket.tag)
    assertTrue(socket.payload.isEmpty())
    val summary = """{$fields,"hasRunningSubprocess":false}"""
    socket.chunk("""{"type":"snapshot","terminals":[$summary],"managerId":"one"}""",
      """{"type":"upsert","terminal":${summary.replace("\"t\"", "\"other\"")}}""")
    runCurrent()
    assertEquals(1, socket.credits)
    assertEquals(2, lists.single().terminals.size)
    socket.chunk("""{"type":"remove",$ids}""")
    runCurrent()
    assertEquals("other", lists.last().terminals.single().key.threadId.value)
    val next = f.connect()
    next.chunk("""{"type":"snapshot","terminals":[],"managerId":"two"}""")
    runCurrent()
    assertEquals(TerminalList(emptyList(), "two"), lists.last())
  }

  @Test
  fun terminalCreditsArePerChunkEvenWithNegotiatedWindowFour() = runTest {
    for (observe in listOf(false, true)) {
      val f = Fixture(this)
      val terminal = if (observe) f.host.observe(backgroundScope, key) else f.host.attach(backgroundScope, key)
      val socket = f.connect(4)
      val id = socket.requests.last().field("id")
      socket.chunk(snapshot("x".repeat(70 * 1024), 0), output("\r\n", 1))
      repeat(12) { index ->
        runCurrent()
        assertEquals(index + 1, socket.frames.count { it.field("_tag") == "Ack" && it.field("requestId") == id })
        socket.chunk(output("y", index + 2L))
      }
      runCurrent()
      assertEquals(13, socket.credits)
      assertEquals("y".repeat(12), terminal.state.value.screen[23].text().trimEnd())
      terminal.detach()
    }
    val f = Fixture(this)
    backgroundScope.launch { f.host.list().collect {} }
    val socket = f.connect(4)
    repeat(4) {
      socket.chunk("""{"type":"snapshot","terminals":[]}""")
      runCurrent()
      assertEquals((it + 1) / 4, socket.credits)
    }
  }

  @Test
  fun queuedChunksPublishOneFrameAndGrantEachCredit() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    val updates = mutableListOf<TerminalFrame>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { terminal.state.toList(updates) }
    socket.chunk(snapshot("a", 0))
    socket.chunk(output("b", 1))
    socket.chunk(output("c", 2))
    runCurrent()
    assertEquals(3, socket.credits)
    assertEquals("abc", updates.filter { it.connected }.single().screen[0].text().trimEnd())
  }

  @Test
  fun historyClearKeepsPasteProtectionAlternateScreenAndStyle() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("main\u001b[?2004h\u001b[?1049h\u001b[?25l\u001b[31mold\u001b]", 0))
    socket.chunk("""{"type":"cleared",$ids}""", output("A", 1))
    runCurrent()
    val paste = async { terminal.paste("one\ntwo") }
    runCurrent()
    assertEquals("\u001b[200~one\rtwo\u001b[201~", socket.payload.field("data"))
    socket.reply()
    paste.await()
    val screen = terminal.state.value.screen
    assertTrue(screen.alternate)
    assertFalse(screen.cursorVisible)
    assertEquals("A", screen[0].text().trimEnd())
    assertEquals(TerminalStyle.INDEXED + 1, screen[0].foreground(0))
    socket.chunk(output("\u001b[?1049l!", 2))
    runCurrent()
    assertEquals("main!", terminal.state.value.screen[0].text().trimEnd())
  }

  @Test
  fun failedChunkDoesNotCommitOutputOrCloseTheNextAttachment() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("ok", 1))
    runCurrent()
    socket.chunk(output("bad", 2), """{"type":"closed",$ids}""", """{"type":"output",$ids}""")
    runCurrent()
    assertEquals(1, socket.credits)
    assertTrue(terminal.state.value.error != null)
    terminal.scrollTo(0)
    assertEquals("ok", terminal.state.value.screen[0].text().trimEnd())
    val next = f.connect()
    assertEquals("1", next.payload.field("afterSequence"))
    next.chunk(snapshot("missing", 2).replace("\"pid\":42,", ""))
    runCurrent()
    assertEquals(0, next.credits)
    assertFalse(terminal.state.value.connected)
  }

  @Test
  fun negativeHistoryStateRejectsTheSnapshotBeforeCredit() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("bad", 1, extra = ""","historySequenceState":-4"""))
    runCurrent()
    assertEquals(0, socket.credits)
    assertFalse(terminal.state.value.connected)
    assertTrue(terminal.state.value.error != null)
  }

  @Test
  fun unexpectedStreamCompletionRetriesOnceOnTheSameSocket() = runTest {
    val f = Fixture(this)
    val terminal = f.host.observe(backgroundScope, key)
    val socket = f.connect()
    socket.chunk(snapshot("hi", 1))
    socket.reply()
    runCurrent()
    assertFalse(terminal.state.value.connected)
    assertTrue(terminal.state.value.error != null)
    assertEquals("1", socket.payload.field("afterSequence"))
    socket.chunk(snapshot("!", 2, extra = ""","incremental":true"""))
    runCurrent()
    assertEquals("hi!", terminal.state.value.screen[0].text().trimEnd())
    assertTrue(terminal.state.value.connected)
    socket.reply()
    runCurrent()
    assertEquals(2, socket.requests.count { it.field("tag") == "terminal.observe" })
    assertFalse(terminal.state.value.connected)
  }

  @Test
  fun detachOrResyncAbortsSplitInputOnlyOnTheOriginalProcess() = runTest {
    for (change in listOf("detach", "resync", "restart")) {
      val f = Fixture(this)
      val terminal = f.host.attach(backgroundScope, key)
      val socket = f.connect()
      socket.chunk(snapshot("", 1))
      runCurrent()
      val split = async { runCatching { terminal.write("x".repeat(70000)) } }
      runCurrent()
      if (change == "detach") terminal.detach()
      else socket.chunk(snapshot("", 2).replace("\"pid\":42", if (change == "resync") "\"pid\":42" else "\"pid\":43"))
      runCurrent()
      socket.reply()
      runCurrent()
      if (change != "restart") {
        assertEquals("abort", socket.payload.field("plainWrite"))
        assertEquals("42", socket.payload.field("expectedPid"))
        socket.reply()
      } else assertEquals(1, socket.requests.count { it.field("tag") == "terminal.write" })
      assertTrue(split.await().isFailure)
    }
  }

  @Test
  fun queuedInputCannotReachAStoppedTerminal() = runTest {
    for (event in listOf("""{"type":"exited",$ids,"exitCode":0,"exitSignal":null}""", """{"type":"error",$ids,"message":"stopped"}""")) {
      val f = Fixture(this)
      val terminal = f.host.attach(backgroundScope, key)
      val socket = f.connect()
      socket.chunk(snapshot("", 1))
      runCurrent()
      val first = async { terminal.write("a") }
      val queued = async { runCatching { terminal.write("b") } }
      runCurrent()
      socket.chunk(event)
      runCurrent()
      socket.reply()
      first.await()
      runCurrent()
      assertEquals(1, socket.requests.count { it.field("tag") == "terminal.write" })
      assertTrue(queued.await().isFailure)
    }
  }
}
