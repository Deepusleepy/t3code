package dev.deepu.fast.core.terminal

import dev.deepu.fast.core.ThreadId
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    suspend fun connect(): Socket {
      val socket = Socket()
      sessions.value = WireSession.open(socket, "ws://host", emptyList(), scope.backgroundScope, { scope.testScheduler.currentTime })
      scope.runCurrent()
      return socket
    }
  }

  @Test
  fun retriesUnansweredAttachThenResumesOnlyConsumedOutputOncePerChunk() = runTest {
    val f = Fixture(this)
    val terminal = f.host.attach(backgroundScope, key, launch)
    val first = f.connect()
    assertEquals("terminal.attach", first.tag)
    assertEquals(" /a ", first.payload.field("cwd"))
    assertEquals(" /b ", first.payload.field("worktreePath"))
    assertEquals("a\"b", first.payload.getValue("env").jsonObject.field("USER_KEY"))
    first.close()
    val second = f.connect()
    assertEquals(first.payload, second.payload)
    assertNull(second.payload["resume"])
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
}
