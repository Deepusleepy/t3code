package dev.deepu.fast.core.testing

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.feed.FeedDeriver
import dev.deepu.fast.core.feed.FeedOutput
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.Database
import java.io.File
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object Golden {
  fun text(name: String): String =
    requireNotNull(Golden::class.java.classLoader.getResource("golden/$name.json")) { "missing golden $name" }.readText(Charsets.UTF_8)

  fun json(name: String): JsonObject = WireJson.parseToJsonElement(text(name)) as JsonObject

  fun values(name: String): List<JsonObject> = (json(name)["values"] as JsonArray).map { it as JsonObject }

  fun manifest(): List<JsonObject> = ((json("manifest")["fixtures"]) as JsonArray).map { it as JsonObject }
}

fun tempDatabase(writer: CoroutineDispatcher? = null, reader: CoroutineDispatcher? = null): Database {
  val dir = Files.createTempDirectory("fast-core").toFile()
  dir.deleteOnExit()
  val path = File(dir, "cache.db").absolutePath
  return if (writer != null && reader != null) Database.open(BundledSQLiteDriver(), path, writer, reader) else Database.open(BundledSQLiteDriver(), path)
}

/**
 * A stand-in for the feed stream: one row per visible item, reusing the previous instance while
 * the item object is unchanged, as the FeedDeriver contract requires.
 */
class TestFeedDeriver : FeedDeriver {
  private val cache = IdentityHashMap<JsonObject, FeedRow>()
  var calls = 0

  override fun derive(input: dev.deepu.fast.core.feed.FeedInput, previous: FeedOutput?): FeedOutput {
    calls++
    val next = IdentityHashMap<JsonObject, FeedRow>()
    val rows = input.visible.map { visible -> (cache[visible.item] ?: rowFor(visible.sourceItemId.value, visible.item)).also { next[visible.item] = it } }
    cache.clear()
    cache.putAll(next)
    return FeedOutput(rows, emptyList())
  }

  private fun rowFor(key: String, item: JsonObject): FeedRow {
    val text = item.string("text") ?: item.string("markdown") ?: ""
    val revision = (item.string("updatedAt").hashCode().toLong() shl 32) xor text.length.toLong() xor (if (item.bool("streaming") == true) 1L else 0L)
    return when (item.string("type")) {
      "assistant_message" ->
        AssistantMessageRow(key, null, revision, MessageId(item.string("messageId") ?: key), listOf(MdParagraph(MdInline(text, emptyList()))), item.bool("streaming") == true)
      "user_message" -> UserMessageRow(key, null, revision, MessageId(item.string("messageId") ?: key), text, emptyList(), 0L, Delivery.Sent)
      else -> UnsupportedRow(key, null, revision, ItemId(key), item.string("type").orEmpty(), item.string("type").orEmpty())
    }
  }
}

class FakeHttp(private val handler: (HttpRequest) -> HttpResponse) : HttpTransport {
  val requests = CopyOnWriteArrayList<HttpRequest>()

  override suspend fun execute(request: HttpRequest): HttpResponse {
    requests.add(request)
    return handler(request)
  }
}

/** A scriptable in-process server end of the socket. */
class FakeConnection(val url: String, val headers: List<Pair<String, String>>, private val listener: WireListener) : WireSocket {
  val fromClient = Channel<JsonObject>(Channel.UNLIMITED)
  @Volatile var open = true
    private set

  override fun send(text: String): Boolean {
    if (!open) return false
    when (val element = WireJson.parseToJsonElement(text)) {
      is JsonArray -> element.forEach { fromClient.trySend(it as JsonObject) }
      else -> fromClient.trySend(element as JsonObject)
    }
    return true
  }

  override fun close() {
    if (!open) return
    open = false
    listener.onClosed(null, null)
  }

  override fun cancel() = kill()

  fun accept() = listener.onOpen()

  fun push(frame: String) {
    if (open) listener.onMessage(frame)
  }

  fun chunk(requestId: String, vararg values: JsonElement) =
    push(JsonObject(mapOf("_tag" to JsonPrimitive("Chunk"), "requestId" to JsonPrimitive(requestId), "values" to JsonArray(values.toList()))).toString())

  fun exitSuccess(requestId: String, value: JsonElement) =
    push(JsonObject(mapOf("_tag" to JsonPrimitive("Exit"), "requestId" to JsonPrimitive(requestId), "exit" to JsonObject(mapOf("_tag" to JsonPrimitive("Success"), "value" to value)))).toString())

  fun kill() {
    if (!open) return
    open = false
    listener.onClosed(java.io.IOException("killed"), null)
  }

  /** Next client frame, skipping acks and pings unless asked for. */
  suspend fun next(skipControl: Boolean = true, timeoutMs: Long = 5_000): JsonObject =
    withTimeout(timeoutMs) {
      while (true) {
        val frame = fromClient.receive()
        val tag = frame.string("_tag")
        if (skipControl && (tag == "Ack" || tag == "Ping")) continue
        return@withTimeout frame
      }
      @Suppress("UNREACHABLE_CODE") error("unreachable")
    }
}

class FakeSockets(private val autoAccept: Boolean = true, private val refuseWith: (() -> Int?)? = null) : WireSocketFactory {
  val connections = Channel<FakeConnection>(Channel.UNLIMITED)
  val all = CopyOnWriteArrayList<FakeConnection>()

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
    val connection = FakeConnection(url, headers, listener)
    all.add(connection)
    val refusal = refuseWith?.invoke()
    if (refusal != null) {
      listener.onClosed(java.io.IOException("refused"), refusal)
      return connection
    }
    if (autoAccept) connection.accept()
    connections.trySend(connection)
    return connection
  }

  suspend fun nextConnection(timeoutMs: Long = 5_000): FakeConnection = withTimeout(timeoutMs) { connections.receive() }
}
