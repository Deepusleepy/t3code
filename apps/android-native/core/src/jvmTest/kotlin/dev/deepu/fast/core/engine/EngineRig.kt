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
import dev.deepu.fast.core.persist.CacheBudget
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class ThreadSeed(trace: Trace, through: Long, val id: ThreadId) {
  private fun renamed(value: JsonObject): JsonObject = if (id.value == "t1") value else json(value.toString().replace("\"t1\"", "\"${id.value}\""))

  val snapshot = renamed(trace.snapshot)
  val events = trace.through(through).map(::renamed)
  val current = if (events.size == trace.events.size) renamed(trace.expected) else null
}

internal class HostThread(val id: ThreadId, private val snapshot: JsonObject, private val shaped: Boolean = false) {
  val happened = ArrayList<JsonObject>()

  val asks = ArrayList<Long?>()
  val requests = ArrayList<JsonObject>()
  var answers = true

  var replays = true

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

  fun inject(vararg values: JsonObject) {
    for (stream in streams) if (stream.open) send(stream, values.toList())
  }

  fun endStreams() {
    for (stream in streams) stream.end()
  }

  /** A subagent at work, which every event the host ever sends says it still is once it [settlesUnseen]. */
  fun startsSubagent() = happen(*subagent("running"))

  fun settlesUnseen() {
    val settled = subagent("completed").associateBy { it.long("sequence") }
    happened.replaceAll { settled[it.long("sequence")] ?: it }
  }

  private fun subagent(status: String): Array<JsonObject> {
    val lifecycle = Trace("lifecycle")
    fun record(of: Long, from: String, at: Long) =
      json(lifecycle.event(of).toString().replace("\"t1\"", "\"${id.value}\"").replace("\"status\":\"$from\"", "\"status\":\"$status\"")).at(at)
    return arrayOf(record(66, "completed", SUBAGENT_AT), record(107, "idle", SUBAGENT_AT + 1))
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

internal const val SUBAGENT_AT = 61L

/** What the real host leaves out for a client that takes deltas: ShellStream.ts, applyShellStreamWireOptions. One for each stream. */
internal class ListDeltas(private val nowMs: () -> Long) {
  private class Sent(val thread: JsonObject, val atMs: Long)

  private val sent = HashMap<String, Sent>()

  fun of(values: List<JsonElement>): List<JsonElement> = values.mapNotNull { value -> delta(value as JsonObject) }

  /** A resume names each thread once, by its last row. */
  fun replayed(values: List<JsonElement>): List<JsonElement> {
    val last = values.withIndex().mapNotNull { (index, value) -> threadOf(value as JsonObject)?.let { it.string("id") to index } }.toMap()
    return of(values.filterIndexed { index, value -> threadOf(value as JsonObject)?.let { last[it.string("id")] == index } ?: true })
  }

  private fun threadOf(value: JsonObject): JsonObject? = if (value.string("kind") == "thread.updated") value.obj("thread") else null

  private fun delta(value: JsonObject): JsonObject? {
    if (value.string("kind") == "snapshot") {
      sent.clear()
      for (thread in value.obj("snapshot")!!["threads"] as? JsonArray ?: JsonArray(emptyList())) remember(thread as JsonObject)
    }
    if (value.string("kind") == "thread.removed") sent -= value.string("threadId")!!
    val thread = threadOf(value) ?: return value
    val id = thread.string("id")!!
    if (value.string("location") != "active") {
      sent -= id
      return value
    }
    val before = sent[id]
    val patch = before?.thread?.let { was -> if (was.keys.all(thread::containsKey)) thread.filter { (key, now) -> was[key] != now } else null }
    if (before == null || patch == null || patch.size > MAX_PATCH_FIELDS) {
      remember(thread)
      return value
    }
    if (nowMs() - before.atMs < UNCHANGED_RESEND_MS && (patch.keys - "updatedAt").isEmpty()) return null
    remember(thread)
    val sequence = value.getValue("sequence")
    if (patch.isEmpty()) return JsonObject(mapOf("kind" to JsonPrimitive("cursor"), "sequence" to sequence))
    return JsonObject(mapOf("kind" to JsonPrimitive("thread.patched"), "sequence" to sequence, "location" to value.getValue("location"), "threadId" to JsonPrimitive(id), "patch" to JsonObject(patch)))
  }

  private fun remember(thread: JsonObject) {
    sent[thread.string("id")!!] = Sent(thread, nowMs())
  }

  private companion object {
    const val UNCHANGED_RESEND_MS = 5_000L
    const val MAX_PATCH_FIELDS = 12
  }
}

internal class HostShell(var snapshot: JsonObject, private val nowMs: () -> Long) {
  val happened = ArrayList<JsonObject>()
  val asks = ArrayList<Long?>()

  var enrichment: JsonObject? = null
  var through: Long? = null

  var resume: ((HostStream, List<JsonElement>) -> Unit)? = null
  var refusal: JsonObject? = null

  var answers = true
  private val streams = LinkedHashMap<HostStream, ListDeltas>()

  fun subscribed(stream: HostStream) {
    val after = stream.request.payload.long("afterSequence")
    asks += after
    if (!answers) return
    refusal?.let { error ->
      stream.fail(error)
      return
    }
    streams.keys.removeAll { !it.open }
    val deltas = ListDeltas(nowMs)
    streams[stream] = deltas
    val values = ArrayList<JsonElement>()
    if (after == null || after > newest) {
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
    stream.emit(deltas.replayed(values) + marker())
  }

  private val newest: Long
    get() = maxOf(happened.lastOrNull()?.long("sequence") ?: snapshot.obj("snapshot")!!.long("snapshotSequence")!!, through ?: 0)

  fun marker(): JsonObject = HostWire.shellSynchronized(through)

  fun happen(vararg events: JsonObject) {
    happened += events
    for ((stream, deltas) in streams) if (stream.open) deltas.of(events.toList()).takeIf { it.isNotEmpty() }?.let(stream::emit)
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

  val events: List<JsonObject> = steps.mapNotNull { it["value"] as? JsonObject }

  fun page(cursor: String): String =
    steps.firstNotNullOf { step -> (step["history"] as? JsonObject)?.takeIf { it.string("cursor") == cursor } }.getValue("page").toString()

  fun event(sequence: Long): JsonObject = events.first { it.long("sequence") == sequence }

  fun through(sequence: Long): List<JsonObject> = events.filter { it.long("sequence")!! <= sequence }
}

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

internal fun textDelta(sequence: Long, offset: Int, chunk: String, done: Boolean = false, id: String = "m2", mirror: String? = "i2"): JsonObject =
  json(
    """{"kind":"text-delta","sequence":$sequence,"target":"${if (mirror == null) "turn-item" else "message"}","id":"$id",${mirror?.let { "\"mirrorItemId\":\"$it\"," } ?: ""}"offset":$offset,"chunk":${JsonPrimitive(chunk)},"done":$done,"occurredAt":"2026-12-15T08:00:00.000Z"}"""
  )

internal fun json(text: String): JsonObject = WireJson.parseToJsonElement(text) as JsonObject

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

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
internal class EngineRig(private val test: TestScope, val host: FakeHost = FakeHost(test.backgroundScope), private val env: String = "e1") {
  val temp = TempStorage()
  val driver = CountingDriver()
  val threads = LinkedHashMap<String, HostThread>()
  val shell = HostShell(Golden.values("shell/snapshot").first()) { test.testScheduler.currentTime }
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

  val portSubscribes = ArrayList<Pair<String, Boolean>>()

  var budget = CacheBudget()
  var residents: Residents? = null
  var ahead: AheadLane? = null

  /** Round trip plus the host's own work for every thread subscribe. */
  var threadAnswerMs = 0L

  var wallAheadMs = 0L

  fun wallMs(): Long = test.testScheduler.currentTime + wallAheadMs
  private var front = Front(inFront = true, epoch = 0)
  private var networkAvailable = true
  var metered = false
  var screenOn = false
  var scrollActive: () -> Boolean = { false }
  lateinit var storage: Storage
  lateinit var owner: Owner
  lateinit var engine: EnvironmentEngine

  var scope: CoroutineScope = test.backgroundScope
  lateinit var fills: GatedFills
  private lateinit var feed: CacheFeed
  private val dispatcher = StandardTestDispatcher(test.testScheduler)
  val pool = CountedDispatcher(dispatcher)
  val decode = HeldDispatcher(dispatcher)
  val owners = HeldDispatcher(pool)

  val turns = HeldDispatcher(pool)

  val disk = HeldDispatcher(dispatcher)

  init {
    host.onCall(SubscribeWire.CONFIG) { Reply.Success(config()) }
    host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      val cfg = config()
      val known = stream.request.payload.string("knownConfigDigest")
      val digest = ConfigDigest.ofConfigJson(cfg.toString())
      val event =
        if (known != null && known == digest) {
          JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshotUnchanged")))
        } else {
          JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to cfg))
        }
      stream.emit(event)
    }
    host.onStream(SubscribeWire.THREAD) { stream ->
      val thread = threads.getValue(stream.request.payload.string("threadId")!!)
      if (threadAnswerMs == 0L) thread.subscribed(stream)
      else
        test.backgroundScope.launch(dispatcher) {
          delay(threadAnswerMs)
          if (stream.open) thread.subscribed(stream)
        }
    }
    host.onStream(SubscribeWire.SHELL) { stream -> shell.subscribed(stream) }
    host.onHttp { request -> pages(request) }
  }

  fun thread(trace: Trace, through: Long = Long.MAX_VALUE, id: ThreadId = ThreadId("t1"), shaped: Boolean = false): HostThread = thread(ThreadSeed(trace, through, id), shaped)

  fun thread(seed: ThreadSeed, shaped: Boolean = false): HostThread =
    HostThread(seed.id, seed.snapshot, shaped).also { thread ->
      thread.happened += seed.events
      thread.current = seed.current
      threads[seed.id.value] = thread
    }

  fun config(): JsonObject =
    json(
      """{"environment":{"serverVersion":"$build","databaseMigration":$migration,"capabilities":{${ackWindow?.let { "\"wsAckWindow\":$it" } ?: ""}}},""" +
        """"threadResumeCompletionMarker":$markers,"shellResumeCompletionMarker":$markers}"""
    )

  suspend fun start(): EngineRig {
    storage = temp.open(test.backgroundScope, disk, driver = driver, budget = budget)
    owner = storage.user.registration(EnvironmentId(env))?.owner ?: storage.pair(env).owner
    feed = CacheFeed(storage.cacheEvents, test.backgroundScope + dispatcher)
    return open()
  }

  suspend fun repair(): EngineRig {
    engine.close()
    owner = storage.pair(env).owner
    return open()
  }

  suspend fun reopen(): EngineRig {
    engine.close()
    return open()
  }

  suspend fun restart(): EngineRig {
    engine.close()
    storage.close()
    return start()
  }

  suspend fun open(): EngineRig {
    val elapsed = { test.testScheduler.currentTime }
    val now = ::wallMs
    val origin = Origin("http", "host", null)
    fills = GatedFills(HttpFillPort(host, origin))
    engine =
      EnvironmentEngine.open(
        EngineConfig(
          owner = owner,
          storage = storage,
          cacheFeed = feed,
          connector = LoggedConnector(WireConnector(host, origin, null, test.backgroundScope + dispatcher, elapsed, liveness), portSubscribes),
          fills = fills,
          scope = scope,
          dispatchers = EngineDispatchers(turns, owners, decode),
          nowMs = now,
          elapsedMs = elapsed,
          front = { front },
          network = { networkAvailable },
          metered = { metered },
          screenOn = { screenOn },
          scrollActive = { scrollActive() },
          ahead = ahead,
          residents = residents ?: Residents(bounds) {},
          faults = { stream, fault -> faults += stream to fault },
          onError = errors::add,
          bounds = bounds.apply { jitter = { it } },
          limits = limits,
        )
      )
    return this
  }

  fun background() {
    front = Front(inFront = false, epoch = front.epoch)
    engine.lifecycleChanged()
  }

  fun network(available: Boolean) {
    networkAvailable = available
    engine.networkChanged()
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

  fun watch(lease: ThreadLease): List<ThreadView> {
    val seen = ArrayList<ThreadView>()
    test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { lease.view.collect { seen += it } }
    return seen
  }

  fun models(lease: ThreadLease): List<ThreadModel> {
    val seen = ArrayList<ThreadModel>()
    test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { lease.model.collect { seen += it } }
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

  fun runNext() = held.removeAt(0).second.run()

  fun release() {
    holding = false
    for ((context, block) in held) inner.dispatch(context, block)
    held.clear()
  }

  fun drop() {
    holding = false
    held.clear()
  }
}

private class LoggedConnector(private val inner: SessionConnector, private val log: MutableList<Pair<String, Boolean>>) : SessionConnector {
  override suspend fun connect(ackWindow: Int, opened: (ask: (StreamAsk) -> Unit) -> Unit, claim: () -> Boolean): SessionPort {
    val port = inner.connect(ackWindow, opened, claim)
    return object : SessionPort by port {
      override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
        log += tag to port.ended.isCompleted
        return port.subscribe(tag, payload, sink)
      }
    }
  }
}

internal operator fun CoroutineScope.plus(dispatcher: CoroutineDispatcher): CoroutineScope = CoroutineScope(coroutineContext + dispatcher)

internal fun EnvironmentEngine.lease(thread: ThreadId): ThreadLease = assertNotNull(open(thread)).also { it.markViewed() }

internal fun ThreadView.live(): ThreadState {
  assertEquals(ViewSource.Live, source)
  return assertIs<ThreadState>(state)
}

/** The page showed a subagent at work, was never empty since, and the first model that says it is current says the subagent is done. */
internal fun List<ThreadModel>.assertSubagentSettlesInPlace() {
  val told = dropWhile { it.rows.isEmpty() }.map { model -> model.status to model.rows.filterIsInstance<SubagentRow>().map { it.status } }
  assertEquals(ThreadStatus.Syncing to listOf(SubagentStatus.Working), told.first { it.first != ThreadStatus.Paused }, "$told")
  assertEquals(emptyList(), told.filter { it.second.size != 1 }, "$told")
  assertEquals(ThreadStatus.Current to listOf(SubagentStatus.Done), told.first { it.first == ThreadStatus.Current }, "$told")
}
