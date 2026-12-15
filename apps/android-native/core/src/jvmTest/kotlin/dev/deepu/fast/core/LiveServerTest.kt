package dev.deepu.fast.core

import dev.deepu.fast.core.auth.InMemoryCredentialStore
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.RunControl
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadScreenState
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.TestFeedDeriver
import dev.deepu.fast.core.testing.tempDatabase
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/** Drops a socket the way a dead network does: no close handshake, nothing delivered after. */
class KillableSockets(private val delegate: WireSocketFactory) : WireSocketFactory {
  @Volatile private var killCurrent: (() -> Unit)? = null
  val opened = java.util.concurrent.atomic.AtomicInteger()

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
    val dead = AtomicBoolean(false)
    val guarded =
      object : WireListener {
        override fun onOpen() {
          if (!dead.get()) listener.onOpen()
        }

        override fun onMessage(text: String) {
          if (!dead.get()) listener.onMessage(text)
        }

        override fun onClosed(failure: Throwable?, httpCode: Int?) {
          if (dead.compareAndSet(false, true)) listener.onClosed(failure, httpCode)
        }
      }
    val socket = delegate.open(url, headers, guarded)
    opened.incrementAndGet()
    killCurrent = {
      if (dead.compareAndSet(false, true)) {
        socket.close()
        listener.onClosed(IOException("killed by test"), null)
      }
    }
    return socket
  }

  fun kill() = killCurrent?.invoke()
}

/**
 * Runs the client against a real seeded T3 server from the perf harness (scripts/perf/env.ts).
 * Enabled with `-PliveServer=<checkout with scripts/perf>` and optionally `-PliveTemplate=<seeded template dir>`.
 */
class LiveServerTest {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val checkout = File(System.getProperty("fast.liveServer"))
  private val template = System.getProperty("fast.liveTemplate").orEmpty()
  private val baseDir = Files.createTempDirectory("fast-live").toFile()
  private val port = freePort()
  private val controlPort = freePort()
  private var env: Process? = null
  private val report = StringBuilder()

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  @AfterTest
  fun tearDown() {
    runCatching { control("POST", "/quit") }
    env?.let { process ->
      if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) process.destroy()
    }
    scope.cancel()
    File(baseDir, "env.log").takeIf { it.exists() }?.copyTo(File("build/perf/live-env.log"), overwrite = true)
    File(baseDir, "server/server.log").takeIf { it.exists() }?.copyTo(File("build/perf/live-server.log"), overwrite = true)
    val out = File("build/perf/live.txt")
    out.parentFile.mkdirs()
    out.writeText(report.toString())
    println(report)
    baseDir.deleteRecursively()
  }

  private fun control(method: String, path: String): JsonObject {
    val connection = URI("http://127.0.0.1:$controlPort$path").toURL().openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.connectTimeout = 2_000
    connection.readTimeout = 120_000
    if (method == "POST") {
      connection.doOutput = true
      connection.outputStream.close()
    }
    val body = (if (connection.responseCode < 400) connection.inputStream else connection.errorStream).readBytes().decodeToString()
    check(connection.responseCode == 200) { "control $path: ${connection.responseCode} $body" }
    return WireJson.parseToJsonElement(body) as JsonObject
  }

  private suspend fun startServer(): JsonObject {
    val server = File(baseDir, "server")
    if (template.isNotEmpty()) {
      val copy = ProcessBuilder("cp", "-Rp", template, File(baseDir, "server.template").path).inheritIO().start()
      check(copy.waitFor() == 0) { "template copy failed" }
    }
    env =
      ProcessBuilder("node", File(checkout, "scripts/perf/env.ts").path, "--base-dir", server.path, "--port", "$port", "--control-port", "$controlPort")
        .directory(checkout)
        .redirectErrorStream(true)
        .redirectOutput(File(baseDir, "env.log"))
        .start()
    val deadline = System.currentTimeMillis() + 15 * 60_000
    while (System.currentTimeMillis() < deadline) {
      check(env!!.isAlive) { "env.ts exited: " + File(baseDir, "env.log").readText().takeLast(4_000) }
      runCatching { return control("GET", "/info") }
      delay(500)
    }
    error("env.ts never became ready")
  }

  private suspend fun <T> StateFlow<T>.await(what: String, timeoutMs: Long = 60_000, predicate: (T) -> Boolean): T =
    try {
      withTimeout(timeoutMs) { first(predicate) }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
      throw AssertionError("timed out waiting for $what; last: ${describe(value)}")
    }

  private fun describe(value: Any?): String {
    if (value !is ThreadScreenState) return value.toString().take(2_000)
    val tail = value.rows.takeLast(4).joinToString(" | ") { row ->
      when (row) {
        is AssistantMessageRow -> "assistant(${row.key}, streaming=${row.streaming}, ${row.blocks.toString().length}ch)"
        is UserMessageRow -> "user(${row.key}, ${row.delivery})"
        else -> "${row::class.simpleName}(${row.key})"
      }
    }
    return "sync=${value.sync} run=${value.composer.run} rows=${value.rows.size} tail=[$tail]"
  }

  private fun ThreadScreenState.lastAssistant(): AssistantMessageRow? = rows.filterIsInstance<AssistantMessageRow>().lastOrNull()

  private fun client(sockets: WireSocketFactory, transport: OkHttpTransport) =
    DefaultFastClient({ tempDatabase() }, InMemoryCredentialStore(), transport, sockets, TestFeedDeriver(), scope, { System.nanoTime() / 1_000_000 }, System::currentTimeMillis)

  @Test
  fun pairOpenStreamKillResumeSendStop() = runBlocking {
    val info = startServer()
    val threads = info["threads"] as JsonObject
    val big = ThreadRef(EnvironmentId(info.string("environmentId")!!), ThreadId(threads.string("rows3000")!!))
    val streamRef = big.copy(threadId = ThreadId(threads.string("stream")!!))
    val shortRef = big.copy(threadId = ThreadId(threads.string("short")!!))
    val transport = OkHttpTransport()
    val sockets = KillableSockets(transport)
    val client = client(sockets, transport)
    client.start()

    val paired = client.pair(control("POST", "/pairing").string("url")!!)
    assertIs<PairResult.Paired>(paired)
    val listed = client.threadList.await("thread list live") { state -> state.sync == SyncState.Live && state.rows.any { it.ref == big } }
    report.appendLine("list rows: ${listed.rows.size}")

    val openedAt = System.nanoTime()
    val bigSession = client.openThread(big)
    val bigState = bigSession.state.await("3000-message thread live") { it.sync == SyncState.Live && it.rows.isNotEmpty() }
    report.appendLine("open 3000-message thread to live: ${(System.nanoTime() - openedAt) / 1_000_000} ms, ${bigState.rows.size} rows in window, history=${bigState.history}")
    bigSession.close()

    val streamSession = client.openThread(streamRef)
    streamSession.state.await("stream thread live") { it.sync == SyncState.Live }
    val before = streamSession.state.value.rows.filterIsInstance<AssistantMessageRow>().size
    control("POST", "/stream?ms=25&chunk=24&bytes=20000")
    streamSession.state.await("streaming reply") { state -> state.rows.filterIsInstance<AssistantMessageRow>().size > before && state.lastAssistant()?.streaming == true }
    delay(2_000)
    val killedAt = streamSession.state.value.lastAssistant()!!.blocks.toString().length
    val opensBefore = sockets.opened.get()
    sockets.kill()
    withTimeout(30_000) { while (sockets.opened.get() == opensBefore) delay(50) }
    val deadline = System.currentTimeMillis() + 120_000
    while (control("GET", "/stream-status").bool("settled") != true) {
      check(System.currentTimeMillis() < deadline) { "stream never settled" }
      delay(500)
    }
    val resumed = streamSession.state.await("reply complete") { it.lastAssistant()?.streaming == false && it.composer.run == RunControl.Idle }
    val resumedText = resumed.lastAssistant()!!.blocks

    val fresh = client(OkHttpTransport(), transport)
    fresh.start()
    assertIs<PairResult.Paired>(fresh.pair(control("POST", "/pairing").string("url")!!))
    val reference = fresh.openThread(streamRef).state.await("fresh snapshot") { it.sync == SyncState.Live && it.lastAssistant()?.streaming == false }
    assertEquals(reference.lastAssistant()!!.blocks, resumedText)
    report.appendLine("stream: killed at ${killedAt} chars of block text, resumed to ${resumedText.toString().length}; matches a fresh snapshot")

    control("POST", "/stream?ms=40&chunk=8&bytes=40000")
    val running = streamSession.state.await("second run running") { it.composer.run is RunControl.Running }.composer.run as RunControl.Running
    val stopAt = System.nanoTime()
    streamSession.stop(running.runId)
    streamSession.state.await("stopped", 30_000) { it.composer.run == RunControl.Idle }
    report.appendLine("stop to idle: ${(System.nanoTime() - stopAt) / 1_000_000} ms")
    streamSession.close()

    val shortSession = client.openThread(shortRef)
    shortSession.state.await("short live") { it.sync == SyncState.Live && it.composer.run == RunControl.Idle }
    val text = "hello from the jvm ${System.nanoTime()}"
    val sentAt = System.nanoTime()
    shortSession.send(text)
    shortSession.state.await("optimistic row", 5_000) { state -> state.rows.any { it is UserMessageRow && it.text == text } }
    val confirmed = shortSession.state.await("server row") { state -> state.rows.any { it is UserMessageRow && it.text == text && !it.key.startsWith("pending:") } }
    assertTrue(confirmed.rows.none { it.key.startsWith("pending:") })
    report.appendLine("send to server-confirmed row: ${(System.nanoTime() - sentAt) / 1_000_000} ms")
    shortSession.state.await("reply settles", 60_000) { it.composer.run == RunControl.Idle && it.lastAssistant()?.streaming == false }
    shortSession.close()
  }
}
