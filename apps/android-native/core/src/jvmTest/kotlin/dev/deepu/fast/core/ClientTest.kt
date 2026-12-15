package dev.deepu.fast.core

import dev.deepu.fast.core.auth.InMemoryCredentialStore
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.RunControl
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadScreenState
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.sync.Backoff
import dev.deepu.fast.core.testing.FakeConnection
import dev.deepu.fast.core.testing.FakeHttp
import dev.deepu.fast.core.testing.FakeSockets
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.TestFeedDeriver
import dev.deepu.fast.core.testing.tempDatabase
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ClientTest {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val ref = ThreadRef(EnvironmentId("env1"), ThreadId("t1"))
  private val trace = (Golden.json("detail/trace-stream")["chunks"] as JsonArray).map { ((it as JsonObject)["values"] as JsonArray).map { value -> value as JsonObject } }

  private val databases = ArrayList<Database>()

  @AfterTest
  fun tearDown() = runBlocking {
    scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
    for (db in databases) db.close()
  }

  private fun database() = tempDatabase().also { databases.add(it) }

  private val http =
    FakeHttp { request ->
      when {
        request.url.endsWith("/.well-known/t3/environment") -> HttpResponse(200, Golden.text("auth/descriptor"))
        request.url.endsWith("/oauth/token") -> HttpResponse(200, Golden.text("auth/token-bearer"))
        request.url.endsWith("/api/auth/pairing-token") -> HttpResponse(200, """{"credential":"WEBCODE","expiresAt":"2026-12-15T09:00:00.000Z"}""")
        else -> HttpResponse(404, "{}")
      }
    }

  private fun client(db: Database, sockets: FakeSockets, credentials: InMemoryCredentialStore = InMemoryCredentialStore()) =
    DefaultFastClient(
      openDatabase = { db },
      credentials = credentials,
      http = http,
      sockets = sockets,
      deriver = TestFeedDeriver(),
      scope = scope,
      nowMs = System::currentTimeMillis,
      liveness = Liveness(idleBeforePingMs = 60_000, pingEveryMs = 60_000, inboundTimeoutMs = 120_000),
      backoff = Backoff(initialMs = 20, maxMs = 100),
      closeGraceMs = 200,
    )

  /** The server end of one socket: answers commands, hands subscriptions to the test. */
  private inner class Server(val connection: FakeConnection) {
    val shellRequests = Channel<JsonObject>(Channel.UNLIMITED)
    val threadRequests = Channel<JsonObject>(Channel.UNLIMITED)
    val commands = Channel<JsonObject>(Channel.UNLIMITED)
    val interrupts = Channel<String>(Channel.UNLIMITED)

    init {
      scope.launch {
        while (true) {
          val frame = runCatching { connection.next(timeoutMs = 60_000) }.getOrNull() ?: break
          when (frame.string("_tag")) {
            "Request" ->
              when (frame.string("tag")) {
                "orchestration.subscribeShell" -> shellRequests.send(frame)
                "orchestration.subscribeThread" -> threadRequests.send(frame)
                "orchestration.dispatchCommand" -> {
                  commands.send(frame.obj("payload")!!)
                  connection.exitSuccess(frame.string("id")!!, JsonObject(mapOf("sequence" to JsonPrimitive(1))))
                }
              }
            "Interrupt" -> interrupts.send(frame.string("requestId")!!)
          }
        }
      }
    }

    suspend fun serveShell() {
      val request = shellRequests.receive()
      connection.chunk(request.string("id")!!, *Golden.values("shell/snapshot").toTypedArray(), JsonObject(mapOf("kind" to JsonPrimitive("synchronized"))))
    }

    suspend fun command(type: String): JsonObject {
      while (true) {
        val command = withTimeout(5_000) { commands.receive() }
        if (command.string("type") == type) return command
      }
    }
  }

  private suspend fun <T> StateFlow<T>.await(what: String, predicate: (T) -> Boolean): T =
    try {
      withTimeout(5_000) { first(predicate) }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
      throw AssertionError("timed out waiting for $what; last state: $value")
    }

  private fun ThreadScreenState.assistantText(): String? = rows.filterIsInstance<AssistantMessageRow>().singleOrNull()?.let { row -> row.blocks.joinToString { it.toString() } }

  private fun userMessage(messageId: String, sequence: Long): JsonObject {
    val event = Golden.values("events/A-message.updated").single()
    val body = event.obj("event")!!
    val payload = JsonObject(body.obj("payload")!! + mapOf("id" to JsonPrimitive(messageId), "role" to JsonPrimitive("user"), "text" to JsonPrimitive("hello"), "threadId" to JsonPrimitive("t1"), "streaming" to JsonPrimitive(false)))
    return JsonObject(event + mapOf("sequence" to JsonPrimitive(sequence), "event" to JsonObject(body + mapOf("payload" to payload, "threadId" to JsonPrimitive("t1")))))
  }

  @Test
  fun pairListOpenStreamResumeSendStopClose() = runBlocking {
    val db = database()
    val sockets = FakeSockets()
    val client = client(db, sockets)
    client.start()

    val paired = client.pair("http://192.168.1.5:3774/pair#token=PAIRCODE")
    assertIs<PairResult.Paired>(paired)
    assertEquals(EnvironmentId("env1"), paired.environment.id)
    assertTrue(http.requests.single { it.url.endsWith("/oauth/token") }.body!!.contains("PAIRCODE"))

    val first = Server(sockets.nextConnection())
    assertTrue(first.connection.headers.contains("Authorization" to "Bearer ACCESS"), first.connection.headers.toString())
    assertTrue(first.connection.url.startsWith("ws://192.168.1.5:3774/ws?orchestrationProtocol=2"), first.connection.url)
    first.serveShell()
    val list = client.threadList.await("thread list") { state -> state.rows.any { it.ref == ref } }
    assertEquals(SyncState.Live, client.threadList.await("live list") { it.sync == SyncState.Live }.sync)
    assertEquals("Fix scroll", list.rows.single { it.ref == ref }.title)

    val session = client.openThread(ref)
    first.command("thread.visit")
    val subscribe = withTimeout(5_000) { first.threadRequests.receive() }
    assertNull(subscribe.obj("payload")!!["afterSequence"])
    val streamId = subscribe.string("id")!!
    first.connection.chunk(streamId, *trace[0].toTypedArray())
    first.connection.chunk(streamId, *trace[1].toTypedArray())
    first.connection.chunk(streamId, trace[2][0])
    session.state.await("first delta") { it.assistantText()?.contains("Hi😀!") == true }
    assertIs<RunControl.Running>(session.state.value.composer.run)
    assertTrue(session.state.value.composer.canSend)

    first.connection.kill()
    val second = Server(sockets.nextConnection())
    second.serveShell()
    val resume = withTimeout(5_000) { second.threadRequests.receive() }
    assertEquals(45L, resume.obj("payload")!!.long("afterSequence"))
    val resumedId = resume.string("id")!!
    second.connection.chunk(resumedId, trace[2][0], trace[2][1])
    session.state.await("done delta") { state -> state.rows.filterIsInstance<AssistantMessageRow>().singleOrNull()?.streaming == false }
    assertTrue(session.state.value.assistantText()!!.contains("Hi😀!") && !session.state.value.assistantText()!!.contains("Hi😀!!"))

    session.stop()
    assertEquals("t1", second.command("thread.stop").string("threadId"))
    session.state.await("stopping") { it.composer.run is RunControl.Stopping }
    second.connection.chunk(resumedId, *trace[3].toTypedArray())
    session.state.await("idle and live") { it.composer.run == RunControl.Idle && it.sync == SyncState.Live }

    session.send("  hello  ")
    val send = second.command("message.dispatch")
    assertEquals("hello", send.string("text"))
    val messageId = send.string("messageId")!!
    val pending = session.state.await("optimistic row") { state -> state.rows.any { it is UserMessageRow && it.messageId.value == messageId } }
    assertEquals(Delivery.Pending, pending.rows.filterIsInstance<UserMessageRow>().single { it.messageId.value == messageId }.delivery)
    second.connection.chunk(resumedId, userMessage(messageId, 49))
    session.state.await("reconciled") { state -> state.rows.none { it.key == "pending:$messageId" } }

    assertEquals("http://192.168.1.5:3774/pair#token=WEBCODE", client.webUrl(ref.environmentId, "/"))

    session.close()
    assertEquals(resumedId, withTimeout(5_000) { second.interrupts.receive() })
  }

  @Test
  fun reopeningACachedThreadShowsRowsBeforeAnyNetwork() = runBlocking {
    val db = database()
    val credentials = InMemoryCredentialStore()
    val sockets = FakeSockets()
    val client = client(db, sockets, credentials)
    client.start()
    assertIs<PairResult.Paired>(client.pair("http://192.168.1.5:3774/pair#token=PAIRCODE"))
    val server = Server(sockets.nextConnection())
    server.serveShell()
    val session = client.openThread(ref)
    val streamId = withTimeout(5_000) { server.threadRequests.receive() }.string("id")!!
    for (chunk in trace) server.connection.chunk(streamId, *chunk.toTypedArray())
    session.state.await("synced") { it.sync == SyncState.Live && it.composer.run == RunControl.Idle }
    session.close()
    withTimeout(5_000) { server.interrupts.receive() }

    val offline = FakeSockets(refuseWith = { 503 })
    val again = client(db, offline, credentials)
    again.start()
    again.prefetch(ref)
    val reopened = again.openThread(ref)
    val cached = reopened.state.await("cached rows") { it.rows.isNotEmpty() }
    assertTrue(cached.assistantText()!!.contains("Hi😀!"))
    assertEquals("Fix scroll", cached.header.title)
    reopened.close()
  }
}
