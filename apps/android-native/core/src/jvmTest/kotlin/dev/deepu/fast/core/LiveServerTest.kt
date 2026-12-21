package dev.deepu.fast.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.auth.AccessTokenResult
import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.CoreDispatchers
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.production
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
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
 * Runs the core against a real seeded T3 server from the perf harness (scripts/perf/env.ts).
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
  private val spawned = LinkedHashSet<ProcessHandle>()
  private val report = StringBuilder()

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  @AfterTest
  fun tearDown() {
    env?.descendants()?.forEach(spawned::add)
    if (env != null) runCatching { control("POST", "/quit") }
    env?.let { process ->
      if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) process.destroy()
    }
    spawned.filter { it.isAlive }.forEach { it.destroy() }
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
      env!!.descendants().forEach(spawned::add)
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
    if (value !is ThreadModel) return value.toString().take(2_000)
    val tail = value.rows.takeLast(4).joinToString(" | ") { row ->
      when (row) {
        is AssistantMessageRow -> "assistant(${row.key}, streaming=${row.streaming}, ${row.text.length}ch)"
        is UserMessageRow -> "user(${row.key}, ${row.delivery})"
        else -> "${row::class.simpleName}(${row.key})"
      }
    }
    return "status=${value.status} stop=${value.stop?.run} rows=${value.rows.size} tail=[$tail]"
  }

  private fun ThreadModel.lastAssistant(): AssistantMessageRow? = rows.filterIsInstance<AssistantMessageRow>().lastOrNull()

  private fun core(sockets: WireSocketFactory, transport: HttpTransport): T3Core {
    val dir = Files.createTempDirectory(baseDir.toPath(), "core").toFile()
    val vault = MemoryVault()
    val core =
      T3Core(
        CorePlatform(
          driver = BundledSQLiteDriver(),
          paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path),
          files = JvmDatabaseFiles,
          fileExists = { File(it).exists() },
          vault = vault,
          proofKeys = SealedProofKeys(vault),
          sockets = sockets,
          http = transport,
          scope = scope,
          dispatchers = CoreDispatchers.production(),
          nowMs = System::currentTimeMillis,
          elapsedMs = { System.nanoTime() / 1_000_000L },
          newId = { UUID.randomUUID().toString() },
          onError = { report.appendLine("core error: $it") },
          appBuild = { "test" },
        )
      )
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    return core
  }

  private fun upstreamCli(vararg args: String) =
    ProcessBuilder("node", File(checkout, "apps/server/src/bin.ts").path, *args, "--base-dir", baseDir.path)
      .directory(baseDir)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
      .apply {
        environment()["T3CODE_HOME"] = baseDir.path
        environment()["T3CODE_TELEMETRY_ENABLED"] = "false"
      }

  /** Starts the checkout's upstream server on [port] and returns it with a fresh pairing link. */
  private suspend fun startUpstream(transport: HttpTransport, origin: String): Pair<Process, String> {
    val server = upstreamCli("serve", "--host", "127.0.0.1", "--port", "$port").redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    try {
      withTimeout(90_000) {
        while (true) {
          check(server.isAlive) { "Upstream server exited before discovery" }
          val code = runCatching { transport.execute(HttpRequest("GET", "$origin/.well-known/t3/environment")).code }.getOrNull()
          if (code == 200) break
          delay(200)
        }
      }
      val issue = upstreamCli("auth", "pairing", "create", "--base-url", origin, "--json").start()
      return try {
        check(issue.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) && issue.exitValue() == 0)
        server to (WireJson.parseToJsonElement(issue.inputStream.bufferedReader().readText()) as JsonObject).string("pairUrl")!!
      } finally {
        if (issue.isAlive) issue.destroy()
      }
    } catch (failure: Throwable) {
      server.descendants().forEach(spawned::add)
      server.destroy()
      throw failure
    }
  }

  @Test
  fun deviceBoundSessionRenewsAndUpgradesAgainstUpstream() = runBlocking {
    val origin = "http://127.0.0.1:$port"
    val transport = OkHttpTransport()
    val (server, link) = startUpstream(transport, origin)
    try {
      val exchanges = java.util.concurrent.atomic.AtomicInteger()
      val renewed = CompletableDeferred<String>()
      val http = HttpTransport { request ->
        val response = transport.execute(request)
        if (request.url.endsWith("/oauth/token")) {
          assertEquals(200, response.code)
          val result = AccessTokenResult.decodeJson(response.body)
          assertEquals("DPoP", result.tokenType)
          assertTrue(result.expiresInSeconds in 3500..3600)
          if (exchanges.incrementAndGet() == 1) {
            return@HttpTransport response.copy(body = response.body.replace(Regex(""""expires_in"\s*:\s*\d+"""), """"expires_in":1"""))
          }
          renewed.complete(result.accessToken)
        }
        response
      }
      val stripHeaders = AtomicBoolean(false)
      val ticketed = CompletableDeferred<Unit>()
      val sockets = KillableSockets(WireSocketFactory { url, headers, listener ->
        if ("wsTicket=" in url) ticketed.complete(Unit)
        transport.open(url, if (stripHeaders.get()) emptyList() else headers, listener)
      })
      val client = core(sockets, http)
      client.startup.await("ready") { it is Startup.Ready }
      assertIs<PairResult.Paired>(client.pair(link))
      client.environments.await("header upgrade") { it.singleOrNull()?.link == LinkStatus.Online }
      assertEquals(2, exchanges.get())
      assertEquals(1, sockets.opened.get())
      report.appendLine("Paired, renewed, and opened with a single header upgrade.")
      val otherDevice = SealedProofKeys(MemoryVault())
      val otherProofs = Proofs(otherDevice.create("other"), System::currentTimeMillis) { UUID.randomUUID().toString() }
      val ticketUrl = "$origin/api/auth/websocket-ticket/rpc"
      val token = renewed.await()
      val hash = unpadded.encode(otherDevice.sha256(token.encodeToByteArray()))
      val headers = listOf("Authorization" to "DPoP $token", "DPoP" to otherProofs.sign("POST", ticketUrl, hash))
      assertEquals(401, transport.execute(HttpRequest("POST", ticketUrl, headers)).code)
      report.appendLine("Upstream rejected a ticket request signed by another device.")
      stripHeaders.set(true)
      sockets.kill()
      withTimeout(15_000) { ticketed.await() }
      client.environments.await("ticket upgrade") { it.singleOrNull()?.link == LinkStatus.Online }
      assertEquals(3, sockets.opened.get())
      assertEquals(2, exchanges.get())
      report.appendLine("Stripped upgrade headers and reconnected with a proof-bound RPC ticket.")
      stripHeaders.set(false)
      val route = checkNotNull(client.host(client.environments.value.single().id))
      val alternate = "http://localhost:$port"
      route.addRoute(alternate)
      route.model.await("verified alternate") { it.routes.any { row -> row.origin == alternate } }
      route.removeRoute(origin)
      client.environments.await("alternate header upgrade") { it.singleOrNull()?.let { host -> host.origin == alternate && host.link == LinkStatus.Online } == true }
      assertEquals(4, sockets.opened.get())
      assertEquals(2, exchanges.get())
      report.appendLine("Switched to a verified second origin with one header upgrade and no new exchange.")
      client.reset()
    } finally {
      server.descendants().forEach(spawned::add)
      server.destroy()
      check(server.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
      transport.client.dispatcher.executorService.shutdown()
      transport.evictIdleConnections()
    }
  }

  @Test
  fun aReconnectToUpstreamOffersItsConfigDigestAndTheServerAnswersUnchanged() = runBlocking {
    val origin = "http://127.0.0.1:$port"
    val transport = OkHttpTransport()
    val (server, link) = startUpstream(transport, origin)
    try {
      val offered = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Boolean>>()
      val replies = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, String>>()
      val opens = java.util.concurrent.atomic.AtomicInteger()
      val sockets = KillableSockets(WireSocketFactory { url, headers, listener ->
        val index = opens.incrementAndGet()
        val socket = transport.open(url, headers, object : WireListener {
          override fun onOpen() = listener.onOpen()

          override fun onMessage(text: String) {
            Regex(""""type"\s*:\s*"(snapshotUnchanged|snapshot|compactSnapshot)"""").find(text)?.let { replies += index to it.groupValues[1] }
            listener.onMessage(text)
          }

          override fun onClosed(failure: Throwable?, httpCode: Int?) = listener.onClosed(failure, httpCode)
        })
        object : WireSocket by socket {
          override fun send(text: String): Boolean {
            if ("subscribeServerConfig" in text) offered += index to ("knownConfigDigest" in text)
            return socket.send(text)
          }
        }
      })
      val client = core(sockets, transport)
      client.startup.await("ready") { it is Startup.Ready }
      assertIs<PairResult.Paired>(client.pair(link))
      client.environments.await("online") { it.singleOrNull()?.link == LinkStatus.Online }
      val first = opens.get()
      withTimeout(15_000) { while (replies.none { it.first == first }) delay(50) }
      assertEquals(listOf(first to false), offered.filter { it.first == first })
      val reconnects = ArrayList<Int>()
      repeat(4) {
        delay(5_000)
        val before = opens.get()
        sockets.kill()
        client.environments.await("reconnected") { it.singleOrNull()?.link == LinkStatus.Online && opens.get() > before }
        val now = opens.get()
        withTimeout(15_000) { while (replies.none { it.first == now }) delay(50) }
        reconnects += now
      }
      report.appendLine("Config offers $offered, replies $replies.")
      assertEquals(reconnects.map { it to true }, offered.filter { it.first in reconnects })
      assertEquals(listOf("snapshotUnchanged", "snapshotUnchanged"), reconnects.takeLast(2).map { socket -> replies.first { it.first == socket }.second })
      report.appendLine("Upstream answered snapshotUnchanged to the reconnect's config digest.")
      client.reset()
    } finally {
      server.descendants().forEach(spawned::add)
      server.destroy()
      check(server.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
      transport.client.dispatcher.executorService.shutdown()
      transport.evictIdleConnections()
    }
  }

  @Test
  fun pairOpenStreamKillResumeSendStop() = runBlocking {
    val info = startServer()
    val threads = info["threads"] as JsonObject
    val big = ThreadRef(EnvironmentId(info.string("environmentId")!!), ThreadId(threads.string("rows3000")!!))
    val streamRef = big.copy(threadId = ThreadId(threads.string("stream")!!))
    val shortRef = big.copy(threadId = ThreadId(threads.string("short")!!))
    val transport = OkHttpTransport()
    val sockets = KillableSockets(transport)
    val core = core(sockets, transport)
    core.startup.await("ready") { it is Startup.Ready }

    assertIs<PairResult.Paired>(core.pair(control("POST", "/pairing").string("url")!!))
    val listed = core.threads.await("thread list") { list -> list.rows.any { it.ref == big } }
    report.appendLine("list rows: ${listed.rows.size}")
    val seeded = threads.keys.map { key -> big.copy(threadId = ThreadId(threads.string(key)!!)) }
    assertEquals(emptyList(), seeded - listed.rows.map { it.ref }.toSet())

    for (row in listed.rows) {
      val handle = core.thread(row.ref)
      val opened = handle.model.await("${row.ref.threadId.value} current") { it.status == ThreadStatus.Current && it.rows.isNotEmpty() }
      if (row.ref == shortRef) {
        handle.folds(opened.rows.filterIsInstance<RunFoldRow>().map { it.key }.toSet())
        val unfolded = handle.model.await("tool work unfolded") { model -> model.rows.any { it is WorkGroupRow } }
        val work = unfolded.rows.filterIsInstance<WorkGroupRow>().flatMap { group -> group.entries.map { it.label } }
        report.appendLine("tool thread work: $work")
      }
      handle.close()
    }
    report.appendLine("opened every listed thread to current")

    val openedAt = System.nanoTime()
    val bigHandle = core.thread(big)
    val bigModel = bigHandle.model.await("3000-message thread current") { it.status == ThreadStatus.Current && it.rows.isNotEmpty() }
    report.appendLine("open 3000-message thread to current: ${(System.nanoTime() - openedAt) / 1_000_000} ms, ${bigModel.rows.size} rows, older=${bigModel.older}")
    bigHandle.close()

    val stream = core.thread(streamRef)
    stream.model.await("stream thread current") { it.status == ThreadStatus.Current }
    val before = stream.model.value.rows.filterIsInstance<AssistantMessageRow>().size
    control("POST", "/stream?ms=25&chunk=24&bytes=20000")
    stream.model.await("streaming reply") { model -> model.rows.filterIsInstance<AssistantMessageRow>().size > before && model.lastAssistant()?.streaming == true }
    delay(2_000)
    val killedAt = stream.model.value.lastAssistant()!!.text.length
    val opensBefore = sockets.opened.get()
    sockets.kill()
    withTimeout(30_000) { while (sockets.opened.get() == opensBefore) delay(50) }
    val deadline = System.currentTimeMillis() + 120_000
    while (control("GET", "/stream-status").bool("settled") != true) {
      check(System.currentTimeMillis() < deadline) { "stream never settled" }
      delay(500)
    }
    val resumed = stream.model.await("reply complete") { it.lastAssistant()?.streaming == false && it.stop == null }
    val resumedText = resumed.lastAssistant()!!.text.toString()

    val freshTransport = OkHttpTransport()
    val fresh = core(freshTransport, freshTransport)
    fresh.startup.await("fresh ready") { it is Startup.Ready }
    assertIs<PairResult.Paired>(fresh.pair(control("POST", "/pairing").string("url")!!))
    val reference = fresh.thread(streamRef).model.await("fresh snapshot") { it.status == ThreadStatus.Current && it.lastAssistant()?.streaming == false }
    assertEquals(reference.lastAssistant()!!.text.toString(), resumedText)
    report.appendLine("stream: killed at $killedAt chars, resumed to ${resumedText.length}; matches a fresh snapshot")

    control("POST", "/stream?ms=40&chunk=8&bytes=40000")
    val running = assertNotNull(stream.model.await("second run running") { it.stop != null }.stop)
    val stopAt = System.nanoTime()
    stream.act(ThreadAction.Stop(running))
    stream.model.await("stopped", 30_000) { it.stop == null }
    report.appendLine("stop to idle: ${(System.nanoTime() - stopAt) / 1_000_000} ms")
    stream.close()

    val short = core.thread(shortRef)
    val ready = short.model.await("short current") { it.status == ThreadStatus.Current && it.stop == null }
    val text = "hello from the jvm ${System.nanoTime()}"
    val sentAt = System.nanoTime()
    assertNotNull(short.send(text, ready.composer))
    short.model.await("pending row", 5_000) { model -> model.rows.any { it is UserMessageRow && it.text == text } }
    short.model.await("server row") { model -> model.rows.any { it is UserMessageRow && it.text == text && it.delivery == Delivery.Sent } }
    report.appendLine("send to server-confirmed row: ${(System.nanoTime() - sentAt) / 1_000_000} ms")
    short.model.await("reply settles", 60_000) { it.stop == null && it.lastAssistant()?.streaming == false }
    short.close()
    assertTrue(report.lines().none { it.startsWith("core error") }, report.toString())
  }
}
