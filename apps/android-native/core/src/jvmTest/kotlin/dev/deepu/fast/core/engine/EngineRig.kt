package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.runtime.Front
import dev.deepu.fast.core.runtime.Residents
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.decodeSnapshot
import dev.deepu.fast.core.testing.decodeThread
import dev.deepu.fast.core.testing.reduced
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The host's side of one thread: a snapshot, everything that happened after it and the streams open
 * on it. A fresh request gets the snapshot and all of it, a resume gets what came after its cursor,
 * and both end in the completion marker.
 */
internal class HostThread(val id: ThreadId, private val snapshot: JsonObject, private val shaped: Boolean = false) {
  val happened = ArrayList<JsonObject>()

  /** The cursor of every subscribe the host took, or null for a fresh one. */
  val asks = ArrayList<Long?>()
  val requests = ArrayList<JsonObject>()
  var answers = true

  /** False for a host that no longer holds the events behind a cursor and answers a resume with a snapshot. */
  var replays = true

  /** Sent once, ahead of the events, in answer to the next resume. */
  var poison: JsonObject? = null
  var refusal: JsonObject? = null

  var sendsCompletionMarker = true

  var answerSubscribe: ((HostStream) -> Boolean)? = null

  var current: JsonObject? = null
  private val streams = ArrayList<HostStream>()

  val openStreams: Int
    get() = streams.count { it.open }

  fun subscribed(stream: HostStream) {
    val after = stream.request.payload.long("afterSequence")
    asks += after
    requests += stream.request.payload
    if (!answers) return
    refusal?.let { error ->
      stream.fail(error)
      return
    }
    streams.removeAll { !it.open }
    streams += stream
    if (answerSubscribe?.invoke(stream) == true) return
    val values = ArrayList<JsonElement>()
    if (after == null || !replays) {
      val base = current ?: snapshot
      val from = base.long("snapshotSequence")!!
      values += base
      for (event in happened) if (event.long("sequence")!! > from) values += event
    } else {
      poison?.let { values += it }
      poison = null
      for (event in happened) if (event.long("sequence")!! > after) values += event
    }
    if (sendsCompletionMarker) values += HostWire.threadSynchronized
    send(stream, values)
  }

  fun happen(vararg events: JsonObject) {
    happened += events
    for (stream in streams) if (stream.open) send(stream, events.toList())
  }

  /** Sends [values] to every open stream without recording them, as a host fault does. */
  fun inject(vararg values: JsonObject) {
    for (stream in streams) if (stream.open) send(stream, values.toList())
  }

  fun endStreams() {
    for (stream in streams) stream.end()
  }

  fun expected(): ThreadState {
    var state = decodeSnapshot(snapshot.toString(), id)
    for (event in happened) state = state.reduced(decodeThread(event.toString(), id), id)
    return state
  }

  private fun send(stream: HostStream, values: List<JsonElement>) {
    if (shaped) stream.replay(JsonArray(listOf(JsonObject(mapOf("values" to JsonArray(values)))))) else stream.emit(values)
  }
}

internal class HostShell(private val snapshot: JsonObject) {
  val happened = ArrayList<JsonObject>()
  val asks = ArrayList<Long?>()

  /** What a resume is answered with ahead of the replay, as a host that refreshes identities first. */
  var enrichment: JsonObject? = null
  var through: Long? = null

  /** Answers a resume in place of the usual reply, given what it would carry before its marker. */
  var resume: ((HostStream, List<JsonElement>) -> Unit)? = null
  var refusal: JsonObject? = null

  /** False for a host that takes a subscribe and never answers it. */
  var answers = true
  private val streams = ArrayList<HostStream>()

  fun subscribed(stream: HostStream) {
    val after = stream.request.payload.long("afterSequence")
    asks += after
    if (!answers) return
    refusal?.let { error ->
      stream.fail(error)
      return
    }
    streams.removeAll { !it.open }
    streams += stream
    val values = ArrayList<JsonElement>()
    if (after == null) {
      values += snapshot
      values += happened
    } else {
      enrichment?.let { values += it }
      for (event in happened) if (event.long("sequence")!! > after) values += event
      resume?.let { answer ->
        answer(stream, values)
        return
      }
    }
    values += marker()
    stream.emit(values)
  }

  fun marker(): JsonObject = HostWire.shellSynchronized(through)

  fun happen(vararg events: JsonObject) {
    happened += events
    for (stream in streams) if (stream.open) stream.emit(events.toList())
  }

  fun expected(): ShellState {
    val codec = ShellStreamCodec()
    var state: ShellState? = null
    for (value in listOf(snapshot) + happened) {
      val reduction = ShellReducer.reduce(state, codec.decode(value.toString()))
      if (reduction is ShellReduction.Applied) state = reduction.state
    }
    return state!!
  }
}

internal class Trace(name: String) {
  private val trace = Golden.json("trace/$name")
  val snapshot = trace.getValue("snapshot") as JsonObject

  val expected = trace.getValue("expected") as JsonObject
  private val steps = (trace.getValue("steps") as JsonArray).map { it as JsonObject }

  /** The stream values of the trace, without the steps that are history replies. */
  val events: List<JsonObject> = steps.mapNotNull { it["value"] as? JsonObject }

  fun page(cursor: String): String =
    steps.firstNotNullOf { step -> (step["history"] as? JsonObject)?.takeIf { it.string("cursor") == cursor } }.getValue("page").toString()

  fun event(sequence: Long): JsonObject = events.first { it.long("sequence") == sequence }

  fun through(sequence: Long): List<JsonObject> = events.filter { it.long("sequence")!! <= sequence }
}

/** A thread of [rows] visible rows whose message m2 (mirrored by item i2) is streaming after the three events it returns. */
internal fun longThread(rows: Int, thread: ThreadId): Pair<JsonObject, List<JsonObject>> {
  val lifecycle = Trace("lifecycle")
  val plain = HeavyThread.plain()
  val projection = plain.obj("projection")!!
  val items = ArrayList((projection.getValue("turnItems") as JsonArray).map { it as JsonObject })
  val visible = ArrayList((projection.getValue("visibleTurnItems") as JsonArray).map { it as JsonObject })
  val template = items.last { it.string("type") == "command_execution" }
  var ordinal = items.size
  while (visible.size < rows) {
    ordinal++
    val item = JsonObject(template + ("id" to JsonPrimitive("i-row-$ordinal")) + ("ordinal" to JsonPrimitive(ordinal)))
    items += item
    visible += JsonObject(visible.last() + ("position" to JsonPrimitive(visible.size)) + ("sourceItemId" to JsonPrimitive("i-row-$ordinal")) + ("item" to item))
  }
  val grown = JsonObject(projection + ("turnItems" to JsonArray(items)) + ("visibleTurnItems" to JsonArray(visible)))
  val snapshot = JsonObject(plain + ("projection" to grown) + ("latestLocalTurnOrdinal" to JsonPrimitive(ordinal)))
  val sequence = snapshot.long("snapshotSequence")!!
  val streaming = listOf(68L, 69L, 70L).mapIndexed { index, source -> json(lifecycle.event(source).toString().replace("\"t1\"", "\"${thread.value}\"")).at(sequence + 1 + index) }
  return snapshot to streaming
}

internal fun JsonObject.at(sequence: Long): JsonObject = JsonObject(this + ("sequence" to JsonPrimitive(sequence)))

internal fun json(text: String): JsonObject = WireJson.parseToJsonElement(text) as JsonObject

/** A fill whose reply waits until the test lets it through. */
internal class GatedFills(private val inner: FillPort) : FillPort {
  var gate: CompletableDeferred<Unit>? = null
  var asked = 0
  var abandoned = 0

  override suspend fun history(thread: ThreadId, cursor: String, optIns: OptInSet): String {
    asked++
    val body = inner.history(thread, cursor, optIns)
    try {
      gate?.await()
    } catch (cancelled: CancellationException) {
      abandoned++
      throw cancelled
    }
    return body
  }
}

/**
 * One app process against a scripted host on virtual time: the real session, store, outbox and
 * engine, with nothing replaced but the socket and the clock. [restart] is a new process over the
 * same files.
 */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
internal class EngineRig(private val test: TestScope, val host: FakeHost = FakeHost(test.backgroundScope), private val env: String = "e1") {
  val temp = TempStorage()
  val driver = CountingDriver()
  val threads = LinkedHashMap<String, HostThread>()
  val shell = HostShell(Golden.values("shell/snapshot").first())
  var build = "0.9.0"
  var migration = 31
  var ackWindow: Int? = null
  var markers = true
  var commandScript: (ClientRequest) -> Reply? = { null }
  val ledger = CommandLedger(host) { request -> commandScript(request) }
  var pages: (HttpRequest) -> HttpResponse = { HttpResponse(404, "") }
  val faults = ArrayList<Pair<StreamKey, StreamFault>>()
  val errors = ArrayList<Throwable>()
  var bounds = EngineBounds()
  var limits = StreamLimits()
  var liveness = Liveness()

  /** Every subscribe the engine put on a session port, with whether that port's socket had already ended. */
  val portSubscribes = ArrayList<Pair<String, Boolean>>()

  /** The process-wide cap the next engine opened reports to. Null: one of its own. */
  var residents: Residents? = null

  /** How far wall time runs ahead of the elapsed clock. */
  var wallAheadMs = 0L
  private var front = Front(inFront = true, epoch = 0)
  lateinit var storage: Storage
  lateinit var owner: Owner
  lateinit var engine: EnvironmentEngine

  /** Where the next engine opened runs. */
  var scope: CoroutineScope = test.backgroundScope
  lateinit var fills: GatedFills
  private lateinit var feed: CacheFeed
  private val dispatcher = StandardTestDispatcher(test.testScheduler)
  val pool = CountedDispatcher(dispatcher)
  val decode = HeldDispatcher(dispatcher)
  val owners = HeldDispatcher(pool)

  /** The engine's own turns. */
  val turns = HeldDispatcher(pool)

  val disk = HeldDispatcher(dispatcher)

  init {
    host.onCall(SubscribeWire.CONFIG) { Reply.Success(config()) }
    host.onStream(SubscribeWire.THREAD) { stream -> threads.getValue(stream.request.payload.string("threadId")!!).subscribed(stream) }
    host.onStream(SubscribeWire.SHELL) { stream -> shell.subscribed(stream) }
    host.onHttp { request -> pages(request) }
  }

  /** A thread of the host that replays [trace] under [id]. */
  fun thread(trace: Trace, through: Long = Long.MAX_VALUE, id: ThreadId = ThreadId("t1"), shaped: Boolean = false): HostThread {
    fun renamed(value: JsonObject): JsonObject = if (id.value == "t1") value else json(value.toString().replace("\"t1\"", "\"${id.value}\""))
    return HostThread(id, renamed(trace.snapshot), shaped).also { thread ->
      for (event in trace.through(through)) thread.happened += renamed(event)
      if (thread.happened.size == trace.events.size) thread.current = renamed(trace.expected)
      threads[id.value] = thread
    }
  }

  fun config(): JsonObject =
    json(
      """{"environment":{"serverVersion":"$build","databaseMigration":$migration,"capabilities":{${ackWindow?.let { "\"wsAckWindow\":$it" } ?: ""}}},""" +
        """"threadResumeCompletionMarker":$markers,"shellResumeCompletionMarker":$markers}"""
    )

  suspend fun start(): EngineRig {
    storage = temp.open(test.backgroundScope, disk, driver = driver)
    owner = storage.user.registration(EnvironmentId(env))?.owner ?: storage.pair(env).owner
    feed = CacheFeed(storage.cacheEvents, test.backgroundScope + dispatcher)
    return open()
  }

  /** Pairs the host again and starts the engine of the new grant. */
  suspend fun repair(): EngineRig {
    engine.close()
    owner = storage.pair(env).owner
    return open()
  }

  /** Closes the engine and opens another for the same grant over the same storage. */
  suspend fun reopen(): EngineRig {
    engine.close()
    return open()
  }

  /** Ends the process in good order and starts another over the same files. */
  suspend fun restart(): EngineRig {
    engine.close()
    storage.close()
    return start()
  }

  /** Opens another engine for the grant without closing the current one. */
  suspend fun open(): EngineRig {
    val elapsed = { test.testScheduler.currentTime }
    val now = { test.testScheduler.currentTime + wallAheadMs }
    val origin = Origin("http", "host", null)
    fills = GatedFills(HttpFillPort(host, origin) { _, _ -> emptyList() })
    engine =
      EnvironmentEngine.open(
        EngineConfig(
          owner = owner,
          storage = storage,
          cacheFeed = feed,
          connector = LoggedConnector(WireConnector(host, origin, { _, _ -> emptyList() }, test.backgroundScope + dispatcher, elapsed, liveness), portSubscribes),
          fills = fills,
          scope = scope,
          dispatchers = EngineDispatchers(turns, owners, decode),
          nowMs = now,
          elapsedMs = elapsed,
          front = { front },
          residents = residents ?: Residents(bounds) {},
          faults = { stream, fault -> faults += stream to fault },
          onError = errors::add,
          bounds = bounds,
          limits = limits,
        )
      )
    return this
  }

  fun background() {
    front = Front(inFront = false, epoch = front.epoch)
    engine.lifecycleChanged()
  }

  fun foreground() {
    front = Front(inFront = true, epoch = front.epoch + 1)
    engine.lifecycleChanged()
  }

  fun pass(ms: Long = 100) {
    test.testScheduler.advanceTimeBy(ms)
    test.runCurrent()
  }

  fun testRunCurrent() = test.runCurrent()

  /** Every view [lease] publishes from now on, none skipped. */
  fun watch(lease: ThreadLease): List<ThreadView> {
    val seen = ArrayList<ThreadView>()
    test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { lease.view.collect { seen += it } }
    return seen
  }

  fun faultsOf(thread: ThreadId): List<StreamFault> = faults.filter { it.first == StreamKey.Thread(thread) }.map { it.second }

  fun assertQuiet() {
    assertEquals(emptyList(), errors.map { it.toString() })
  }
}

@kotlin.OptIn(InternalCoroutinesApi::class)
internal class CountedDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher(), Delay by (inner as Delay) {
  var ran = 0

  override fun dispatch(context: CoroutineContext, block: Runnable) =
    inner.dispatch(context) {
      ran++
      block.run()
    }
}

/**
 * A dispatcher that can keep what is handed to it waiting, to put a late result after whatever the
 * test does meanwhile. It keeps the virtual clock of the dispatcher it wraps, so a delay on it never
 * falls back to real time.
 */
@kotlin.OptIn(InternalCoroutinesApi::class)
internal class HeldDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher(), Delay by (inner as Delay) {
  private val held = ArrayList<Pair<CoroutineContext, Runnable>>()
  var holding = false

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    if (holding) held += context to block
    else
      inner.dispatch(context) {
        if (holding) held += context to block else block.run()
      }
  }

  fun release() {
    holding = false
    for ((context, block) in held) inner.dispatch(context, block)
    held.clear()
  }

  /** Forgets what it holds, as a process that was killed never runs it. */
  fun drop() {
    holding = false
    held.clear()
  }
}

private class LoggedConnector(private val inner: SessionConnector, private val log: MutableList<Pair<String, Boolean>>) : SessionConnector {
  override suspend fun connect(ackWindow: Int): SessionPort {
    val port = inner.connect(ackWindow)
    return object : SessionPort by port {
      override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
        log += tag to port.ended.isCompleted
        return port.subscribe(tag, payload, sink)
      }
    }
  }
}

internal operator fun CoroutineScope.plus(dispatcher: CoroutineDispatcher): CoroutineScope = CoroutineScope(coroutineContext + dispatcher)

/** A lease on [thread] whose screen has drawn it, so it stays in memory for a while after release. */
internal fun EnvironmentEngine.lease(thread: ThreadId): ThreadLease = assertNotNull(open(thread)).also { it.markViewed() }

internal fun ThreadView.live(): ThreadState {
  assertEquals(ViewSource.Live, source)
  return assertIs<ThreadState>(state)
}
