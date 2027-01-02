package dev.deepu.fast.core.engine

import dev.deepu.fast.core.auth.WrongHost
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.lane.wire.DirectEndpoint
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.HostEnvironment
import dev.deepu.fast.core.lane.wire.HostPolicy
import dev.deepu.fast.core.lane.wire.HostProvider
import dev.deepu.fast.core.lane.wire.HostSettings
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RequestNotSent
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.SessionEnd
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.DispatchOutcome
import dev.deepu.fast.core.outbox.dispatchOutcome
import dev.deepu.fast.core.wire.FrameSink
import dev.deepu.fast.core.wire.FrameSlicer
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers
import dev.deepu.fast.core.wire.stringOrSkipped
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One authorized socket behind [SessionPort]. Frames are routed on the socket's own thread as they
 * arrive: a chunk reaches its stream as bounds into the frame text and nothing is parsed to route
 * it, so a pong or an exit never waits behind a large chunk. Streams and pending calls are held in
 * maps that are replaced, never changed, so routing takes no lock. A session never reconnects.
 */
@OptIn(ExperimentalAtomicApi::class)
class WireSession
private constructor(
  private val scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val liveness: Liveness,
  private val ackWindow: Int,
  private val configMemory: ConfigMemory?,
) : SessionPort, WireListener {
  private class Stream(val id: String, val sink: StreamSink, @Volatile var heardAtMs: Long, val immediateAck: Boolean = false) {
    val ackFrame = RpcFrames.ack(id)
    val received = AtomicInt(0)
    @Volatile var caughtUp = false
  }

  private class Call<T>(val tag: String, val reply: CompletableDeferred<T>, val chars: Int, val parseSuccess: (JsonReader) -> T)

  private class Sent<T>(val id: String, val call: Call<T>)

  private val streams = AtomicReference<Map<String, Stream>>(emptyMap())
  private val ahead = AtomicReference<Map<String, AskedAhead>>(emptyMap())
  private val aheadChars = AtomicLong(0)
  private val calls = AtomicReference<Map<String, Call<*>>>(emptyMap())
  private val probe = AtomicReference<CompletableDeferred<Boolean>?>(null)
  private val requestIds = AtomicLong(0)
  private val opened = CompletableDeferred<Unit>()
  private val loss = CompletableDeferred<SessionLoss>()
  private val slicer = FrameSlicer()
  private val exitReader = JsonReader()
  private val configStarted = AtomicBoolean(false)
  @Volatile private var socketRef: WireSocket? = null
  private var configWatch: Job? = null

  @Volatile private var refusedWith: Int? = null
  @Volatile private var unclaimed: Job? = null
  private var partList: ArrayList<String>? = null
  private var partsLength = 0
  private var arriving: Stream? = null
  private var tooMuch = false
  private var configAskedAtMs = 0L
  @Volatile private var pingAskedAtMs = 0L
  private val later = Channel<ServerInfo>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  override val ended: Deferred<SessionLoss>
    get() = loss

  @Volatile
  override var heardAtMs = nowMs()
    private set

  @Volatile
  override var firstAnswerMs = 0L
    private set

  @Volatile
  override var pingRttMs = 0L
    private set

  override val isLoading: Boolean
    get() = streams.load().values.any { !it.caughtUp }

  /**
   * What still has to be uploaded goes before a ping, and what is already on its way down goes before the answer. A host that
   * sends large messages in parts is heard with each of them. How long a part takes depends on how thin the network is, which a
   * quick first answer does not tell. An older host is not heard before the whole message is here.
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  override val extraPatienceMs: Long
    get() {
      val uploading = uploadMs(calls.load().values.sumOf { it.chars })
      if (!isLoading) return uploading
      val splits = config.isCompleted && !config.isCancelled && config.getCompleted().ackWindow != null
      return uploading + if (splits) PART_MS else (40 * firstAnswerMs).coerceIn(WHOLE_MESSAGE_LEAST_MS, WHOLE_MESSAGE_MOST_MS)
    }

  private val config = CompletableDeferred<ServerInfo>()

  override val info: Deferred<ServerInfo>
    get() = config

  override val laterConfigs: Flow<ServerInfo>
    get() = later.receiveAsFlow()

  override val commands: CommandPort = CommandPort { payload ->
    val sent = write(CommandWire.DISPATCH, payload) { reader ->
      var sequence = Seq.None
      if (reader.isObject()) {
        reader.beginObject()
        while (true) {
          when (reader.nextKeyString() ?: break) {
            "sequence" -> sequence = Seq(reader.readCount())
            else -> reader.skipValue()
          }
        }
      } else reader.skipValue()
      sequence
    } ?: return@CommandPort NOT_SENT
    scope.async(start = CoroutineStart.UNDISPATCHED) { dispatchOutcome { reply(sent) } }
  }

  companion object {
    private val NOT_SENT = CompletableDeferred<DispatchOutcome>(DispatchOutcome.NotSent)
    const val MAX_ACK_WINDOW = 32

    /** Added to a socket's address, asks the host to send a large message in parts, each marked but the last. A host that cannot ignores it. */
    const val FRAME_PARTS = "&frameParts=1"
    private const val PART_MARK = '\u001e'
    private const val REQUEST_ID = "\"requestId\":\""
    private const val FRAME_HEAD_CHARS = 128
    private const val MAX_PARTS_CHARS = 64 * 1024 * 1024
    internal const val MAX_AHEAD_CHARS = 4L * 1024 * 1024
    private const val UNCLAIMED_MS = 2_000L
    /** A part of 48 KB takes 3 s at 128 kbit/s. */
    private const val PART_MS = 4_000L
    private const val WHOLE_MESSAGE_LEAST_MS = 5_000L
    private const val WHOLE_MESSAGE_MOST_MS = 30_000L
    private const val QUICK_UPLOAD_CHARS = 1_024
    private const val SLOWEST_CHARS_PER_MS = 4

    /** How long an upload of [chars] may take on the slowest network the host's own limits allow for, 32 kbit/s. */
    private fun uploadMs(chars: Int): Long = ((chars - QUICK_UPLOAD_CHARS) / SLOWEST_CHARS_PER_MS).coerceAtLeast(0).toLong()

    /**
     * Opens the socket and asks the host about itself in the same breath. [ackWindow] above 1 must
     * also be in [url] as `ackWindow`, and only for a host that advertises `wsAckWindow`. The session comes back as soon as
     * the socket is open, with [info] still on its way.
     */
    suspend fun open(
      factory: WireSocketFactory,
      url: String,
      headers: List<Pair<String, String>>,
      scope: CoroutineScope,
      nowMs: () -> Long,
      liveness: Liveness = Liveness(),
      ackWindow: Int = 1,
    ): WireSession = open(factory, url, headers, scope, nowMs, liveness, ackWindow, null)

    internal suspend fun open(
      factory: WireSocketFactory,
      url: String,
      headers: List<Pair<String, String>>,
      scope: CoroutineScope,
      nowMs: () -> Long,
      liveness: Liveness = Liveness(),
      ackWindow: Int = 1,
      configMemory: ConfigMemory? = null,
    ): WireSession {
      val session = WireSession(scope, nowMs, liveness, ackWindow.coerceIn(1, MAX_ACK_WINDOW), configMemory)
      session.socketRef = factory.open(url, headers, session)
      if (session.opened.isCompleted && !session.loss.isCompleted) session.startConfig()
      val inTime =
        try {
          withTimeoutOrNull(liveness.openTimeoutMs) { session.opened.await() }
        } catch (cancelled: CancellationException) {
          session.socketRef?.cancel()
          throw cancelled
        }
      if (inTime == null) {
        session.socketRef?.cancel()
        session.end(SessionLoss("open timed out"))
      }
      if (session.loss.isCompleted) {
        throw ConnectFailure(ConnectFailureKind.of(session.refusedWith))
      }
      session.startConfig()
      return session
    }

    internal fun readConfig(r: JsonReader): ServerInfo {
      r.peek()
      val start = r.pos
      val pooled = r.poolStrings()
      if (!pooled.isObject()) throw WireFault("server config is not an object")
      var hasEnvironment = false
      var envId: String? = null
      var build: String? = null
      var migration: Int? = null
      var threadMarker = false
      var shellMarker = false
      var ackWindow: Int? = null
      var environment: HostEnvironment? = null
      var providers: List<HostProvider>? = null
      var settings: HostSettings? = null
      var homeDirectory: String? = null
      var scratchWorkspaceRoot: String? = null
      var managedPolicy: HostPolicy? = null
      var newProjectsRoot: String? = null
      var directEndpoints: List<DirectEndpoint> = emptyList()
      var configFailure: Throwable? = null
      try {
        pooled.readMembers(ServerConfigFullKeys) { key ->
          when (key) {
            ServerConfigFullKeys.environment -> {
              if (!pooled.isObject()) throw WireFault("server config without environment")
              hasEnvironment = true
              pooled.peek()
              val envStart = pooled.pos
              pooled.readMembers(ServerEnvKeys) { inner ->
                when (inner) {
                  ServerEnvKeys.environmentId -> envId = pooled.stringOrSkipped()
                  ServerEnvKeys.serverVersion -> build = pooled.stringOrSkipped()
                  ServerEnvKeys.databaseMigration -> migration = pooled.intOrSkipped()
                  ServerEnvKeys.capabilities -> if (pooled.isObject()) pooled.readMembers(ServerCapKeys) { ackWindow = pooled.intOrSkipped() } else pooled.skipValue()
                }
              }
              val envEnd = pooled.pos
              if (configFailure == null) {
                pooled.pos = envStart
                try {
                  environment = HostEnvironment.read(pooled)
                } catch (e: Throwable) {
                  configFailure = e
                }
                pooled.pos = envEnd
              }
            }
            ServerConfigFullKeys.threadResumeCompletionMarker -> threadMarker = pooled.trueOrSkipped()
            ServerConfigFullKeys.shellResumeCompletionMarker -> shellMarker = pooled.trueOrSkipped()
            ServerConfigFullKeys.providers -> {
              if (configFailure == null) {
                val list = ArrayList<HostProvider>()
                try {
                  pooled.beginArray()
                  while (pooled.nextElement()) if (pooled.isObject()) list.add(HostProvider.read(pooled)) else pooled.skipValue()
                  providers = list
                } catch (e: Throwable) {
                  configFailure = e
                  throw e
                }
              } else {
                pooled.skipValue()
              }
            }
            ServerConfigFullKeys.settings -> {
              if (configFailure == null) {
                try {
                  settings = HostSettings.read(pooled)
                } catch (e: Throwable) {
                  configFailure = e
                  throw e
                }
              } else {
                pooled.skipValue()
              }
            }
            ServerConfigFullKeys.homeDirectory -> homeDirectory = if (pooled.readNull()) null else pooled.readString()
            ServerConfigFullKeys.scratchWorkspaceRoot -> scratchWorkspaceRoot = if (pooled.readNull()) null else pooled.readString()
            ServerConfigFullKeys.managedPolicy -> {
              if (configFailure == null) {
                try {
                  managedPolicy = if (pooled.readNull()) null else HostPolicy.read(pooled)
                } catch (e: Throwable) {
                  configFailure = e
                  throw e
                }
              } else {
                pooled.skipValue()
              }
            }
            ServerConfigFullKeys.newProjectsRoot -> newProjectsRoot = if (pooled.readNull()) null else pooled.readString()
            ServerConfigFullKeys.directEndpoints -> {
              if (configFailure == null) {
                if (pooled.readNull()) {
                  directEndpoints = emptyList()
                } else {
                  val list = ArrayList<DirectEndpoint>()
                  try {
                    pooled.beginArray()
                    while (pooled.nextElement()) if (pooled.isObject()) list.add(DirectEndpoint.read(pooled)) else pooled.skipValue()
                    directEndpoints = list
                  } catch (e: Throwable) {
                    configFailure = e
                    throw e
                  }
                }
              } else {
                pooled.skipValue()
              }
            }
          }
        }
      } catch (e: Throwable) {
        r.pos = start
        return readServerInfo(r).also { it.config = Result.failure(configFailure ?: e) }
      }
      if (!hasEnvironment) throw WireFault("server config without environment")
      val configResult: Result<HostConfig> =
        if (configFailure != null) {
          Result.failure(configFailure!!)
        } else {
          val env = environment
          val prov = providers
          val sett = settings
          if (env == null) Result.failure(WireFault("missing HostConfig.environment"))
          else if (prov == null) Result.failure(WireFault("missing HostConfig.providers"))
          else if (sett == null) Result.failure(WireFault("missing HostConfig.settings"))
          else Result.success(HostConfig(env, prov, sett, homeDirectory, scratchWorkspaceRoot, managedPolicy, newProjectsRoot, directEndpoints))
        }
      return ServerInfo(build ?: throw WireFault("server config without a version"), migration, threadMarker, shellMarker, ackWindow).also {
        it.environmentId = envId
        it.config = configResult
      }
    }

    internal fun readServerInfo(r: JsonReader): ServerInfo {
      if (!r.isObject()) throw WireFault("server config is not an object")
      var hasEnvironment = false
      var envId: String? = null
      var build: String? = null
      var migration: Int? = null
      var threadMarker = false
      var shellMarker = false
      var ackWindow: Int? = null
      r.readMembers(ServerConfigKeys) { key ->
        when (key) {
          ServerConfigKeys.environment -> {
            if (!r.isObject()) throw WireFault("server config without environment")
            hasEnvironment = true
            r.readMembers(ServerEnvKeys) { inner ->
              when (inner) {
                ServerEnvKeys.environmentId -> envId = r.stringOrSkipped()
                ServerEnvKeys.serverVersion -> build = r.stringOrSkipped()
                ServerEnvKeys.databaseMigration -> migration = r.intOrSkipped()
                ServerEnvKeys.capabilities -> if (r.isObject()) r.readMembers(ServerCapKeys) { ackWindow = r.intOrSkipped() } else r.skipValue()
              }
            }
          }
          ServerConfigKeys.threadResumeCompletionMarker -> threadMarker = r.trueOrSkipped()
          ServerConfigKeys.shellResumeCompletionMarker -> shellMarker = r.trueOrSkipped()
        }
      }
      if (!hasEnvironment) throw WireFault("server config without environment")
      return ServerInfo(build ?: throw WireFault("server config without a version"), migration, threadMarker, shellMarker, ackWindow).also { it.environmentId = envId }
    }

    private fun JsonReader.intOrSkipped(): Int? = if (isNumber()) readLong().toInt() else null.also { skipValue() }

    private fun JsonReader.trueOrSkipped(): Boolean = if (isBoolean()) readBoolean() else false.also { skipValue() }
  }

  private fun startConfig() {
    if (!configStarted.compareAndSet(false, true)) return
    if (loss.isCompleted) return
    configAskedAtMs = nowMs()
    configWatch = scope.launch {
      while (true) {
        val left = heardAtMs + liveness.configTimeoutMs - nowMs()
        if (left <= 0) break
        delay(left)
      }
      failConfig(ReplyTimeout(SubscribeWire.CONFIG_STREAM))
    }
    if (configMemory?.streamUnsupported == true) startLegacyConfig() else startConfigStream()
  }

  private fun startConfigStream() {
    val memory = configMemory
    val offered = memory?.held()?.takeIf { it.cache.environmentId == memory.environmentId && it.cache.reader == memory.appBuild }
    val id = nextId()
    put(streams, id, Stream(id, ConfigSink(id, offered), nowMs()).also { it.caughtUp = true })
    val sent = !loss.isCompleted && socketRef?.send(RpcFrames.request(id, SubscribeWire.CONFIG_STREAM, SubscribeWire.config(offered?.cache?.digest))) == true
    if (!sent && take(streams, id) != null) failConfig(RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))
  }

  private inner class ConfigSink(private val id: String, private val offered: HeldConfig?) : StreamSink {
    private var first: ServerInfo? = null

    override fun chunk(text: String, start: Int, end: Int) {
      try {
        val r = JsonReader(text, start, end)
        r.beginArray()
        while (r.nextElement()) {
          val known = first
          val info = readConfigEvent(r, text, offered, known)
          if (known == null) {
            if (info == null) {
              stopConfigStream(id)
              startLegacyConfig()
              return
            }
            if (!settle(info)) {
              stopConfigStream(id)
              return
            }
            first = info
          } else if (info != null && info.environmentId == known.environmentId) {
            later.trySend(info)
          }
        }
        if (first == null) throw WireFault("empty server config chunk")
      } catch (failure: RuntimeException) {
        stopConfigStream(id)
        if (first == null) failConfig(failure) else abandon()
        return
      }
      streams.load()[id]?.let(::acknowledge)
    }

    override fun ended(end: StreamEnd) {
      if (first != null) {
        if (end is StreamEnd.Refused && end.kind == RefusalKind.Forbidden) abandon()
        later.close()
        return
      }
      when (end) {
        is StreamEnd.Refused ->
          when {
            end.failure.isUnknownMethod() -> {
              configMemory?.streamUnsupported = true
              startLegacyConfig()
            }
            end.kind == RefusalKind.Forbidden -> failConfig(RpcFailed(SubscribeWire.CONFIG_STREAM, end.failure))
            else -> startLegacyConfig()
          }
        StreamEnd.Lost -> failConfig(ConnectionLost(SessionEnd.Closed(TransportUnreachable("connection lost"), null)))
        StreamEnd.Completed -> failConfig(WireFault("server config stream ended without a snapshot"))
      }
    }
  }

  private fun stopConfigStream(id: String) {
    if (take(streams, id) != null && !loss.isCompleted) socketRef?.send(RpcFrames.interrupt(id))
    later.close()
  }

  private fun failConfig(cause: Throwable) {
    configWatch?.cancel()
    config.completeExceptionally(cause)
    later.close()
  }

  private fun settle(info: ServerInfo): Boolean {
    if (configMemory != null && info.environmentId != configMemory.environmentId) {
      failConfig(WrongHost())
      return false
    }
    configWatch?.cancel()
    firstAnswerMs = nowMs() - configAskedAtMs
    if (!config.complete(info)) return false
    if (ahead.load().isNotEmpty()) {
      unclaimed = scope.launch {
        delay(UNCLAIMED_MS)
        dropAhead()
      }
    }
    return true
  }

  /**
   * A stream asked for before the host was known. It keeps what arrives until a subscriber takes it over, which happens only on a
   * session whose host proved itself, and then hands on everything in the order it came.
   */
  private inner class AskedAhead(val id: String, val ask: StreamAsk) : StreamSink {
    private val waiting = AtomicReference<List<(StreamSink) -> Unit>?>(emptyList())
    @Volatile private var taker: StreamSink? = null

    override fun chunk(text: String, start: Int, end: Int) {
      if (waiting.load() != null && aheadChars.addAndFetch((end - start).toLong()) > MAX_AHEAD_CHARS) dropAhead()
      pass { it.chunk(text, start, end) }
    }

    override fun ended(end: StreamEnd) = pass { it.ended(end) }

    private fun pass(event: (StreamSink) -> Unit) {
      while (true) {
        val held = waiting.load() ?: return event(checkNotNull(taker))
        if (waiting.compareAndSet(held, held + event)) return
      }
    }

    fun handTo(sink: StreamSink) {
      taker = sink
      while (true) {
        val held = waiting.load() ?: return
        if (held.isEmpty()) {
          if (waiting.compareAndSet(held, null)) return
        } else if (waiting.compareAndSet(held, emptyList())) {
          for (event in held) event(sink)
        }
      }
    }
  }

  override fun askAhead(ask: StreamAsk) {
    if (config.isCompleted || loss.isCompleted) return
    val asked = AskedAhead(nextId(), ask)
    put(ahead, asked.id, asked)
    put(streams, asked.id, Stream(asked.id, asked, nowMs()))
    if (socketRef?.send(RpcFrames.request(asked.id, ask.tag, ask.payload)) != true) forget(asked)
  }

  private fun forget(asked: AskedAhead): Boolean = take(ahead, asked.id) != null && take(streams, asked.id) != null

  /** Nobody wants these answers, or there is more of them than an unknown host may put in memory. */
  private fun dropAhead() {
    for (asked in ahead.load().values) if (forget(asked) && !loss.isCompleted) socketRef?.send(RpcFrames.interrupt(asked.id))
  }

  private fun takeOver(tag: String, payload: String, sink: StreamSink): StreamHandle? {
    val asked = ahead.load().values.firstOrNull { it.ask.tag == tag && it.ask.payload == payload } ?: return null
    if (take(ahead, asked.id) == null) return null
    val stream = streams.load()[asked.id]
    val handle = Handle(stream ?: Stream(asked.id, asked, nowMs()))
    asked.handTo(sink)
    return handle
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun startLegacyConfig() {
    val sent = write(SubscribeWire.CONFIG, "{}", parseSuccess = ::readConfig)
    if (sent == null) {
      failConfig(RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))
      return
    }
    sent.call.reply.invokeOnCompletion { cause ->
      take(calls, sent.id)
      if (cause != null) failConfig(cause) else settle(sent.call.reply.getCompleted())
      later.close()
    }
  }

  /** The info one config event carries, or null for an event that carries none. */
  private fun readConfigEvent(r: JsonReader, text: String, offered: HeldConfig?, known: ServerInfo?): ServerInfo? {
    if (!r.isObject()) throw WireFault("server config event is not an object")
    var type: String? = null
    var configStart = -1
    var configEnd = -1
    var payload: String? = null
    var stamps: String? = null
    r.readMembers(ConfigEventKeys) { key ->
      when (key) {
        ConfigEventKeys.type -> type = r.stringOrSkipped()
        ConfigEventKeys.payload -> payload = r.readRaw()
        ConfigEventKeys.stamps -> stamps = r.readRaw()
        ConfigEventKeys.config -> {
          r.peek()
          configStart = r.pos
          r.skipValue()
          configEnd = r.pos
        }
      }
    }
    return when (type) {
      "snapshotUnchanged" -> {
        if (offered == null) return null
        offered.cache.toUnchangedInfo(offered.facts).also { it.stamps = stamps?.let(ConfigDelta::stamps) }
      }
      "snapshot", "compactSnapshot" -> {
        if (configStart < 0 || configEnd < configStart) throw WireFault("server config event missing config")
        val next = r.pos
        r.pos = configStart
        readConfig(r).also { info ->
          r.pos = next
          if (configMemory != null && info.config?.isSuccess == true) {
            val raw = text.substring(configStart, configEnd)
            val isCompact = type == "compactSnapshot"
            info.pendingDigest = scope.async { ConfigDigest.ofConfigJson(raw, compact = isCompact) }
          }
        }
      }
      "providerStatuses", "providerStatusDeltas", "settingsUpdated", "settingsPatched", "discoveryUpdated", "checkStampsUpdated" -> {
        if (known == null) return null
        val delta = ConfigDelta(checkNotNull(type), payload ?: throw WireFault("missing config update"))
        known.copy().also {
          it.environmentId = known.environmentId
          it.delta = delta
        }
      }
      else -> null
    }
  }

  override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
    takeOver(tag, payload, sink)?.let { return it }
    val stream = Stream(nextId(), sink, nowMs(), immediateAck = tag == "terminal.attach" || tag == "terminal.observe")
    put(streams, stream.id, stream)
    val sent = !loss.isCompleted && socketRef?.send(RpcFrames.request(stream.id, tag, payload)) == true
    if (!sent && take(streams, stream.id) != null) sink.ended(StreamEnd.Lost)
    return Handle(stream)
  }

  private fun acknowledge(stream: Stream) {
    if ((stream.immediateAck || ackWindow == 1 || stream.received.incrementAndFetch() % ackWindow == 0) && !loss.isCompleted) socketRef?.send(stream.ackFrame)
  }

  private inner class Handle(private val stream: Stream) : StreamHandle {
    override val heardAtMs: Long
      get() = stream.heardAtMs

    override fun ack() = acknowledge(stream)

    override fun caughtUp() {
      stream.caughtUp = true
    }

    override fun cancel() {
      if (take(streams, stream.id) != null && !loss.isCompleted) socketRef?.send(RpcFrames.interrupt(stream.id))
    }
  }

  /** One ping is out at a time. Who asks while it is waits for the same answer. */
  override fun probe(): Deferred<Boolean> {
    while (true) {
      probe.load()?.let { return it }
      val mine = CompletableDeferred<Boolean>()
      if (!probe.compareAndSet(null, mine)) continue
      pingAskedAtMs = nowMs()
      if (loss.isCompleted || socketRef?.send(RpcFrames.PING) != true) mine.complete(false)
      return mine
    }
  }

  override fun close() {
    socketRef?.close()
    end(SessionLoss("closed by the client"))
  }

  override fun abandon() {
    socketRef?.cancel()
    end(SessionLoss("the host stopped answering"))
  }

  override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T =
    reply(write(tag, payload, parseSuccess = read) ?: throw RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))

  override suspend fun <T> guardedCall(tag: String, payload: String, read: (JsonReader) -> T, allowed: () -> Boolean): T =
    reply(write(tag, payload, allowed, read) ?: throw RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))

  private fun <T> write(tag: String, payload: String, allowed: (() -> Boolean)? = null, parseSuccess: (JsonReader) -> T): Sent<T>? {
    val id = nextId()
    val call = Call(tag, CompletableDeferred(), payload.length, parseSuccess)
    val frame = RpcFrames.request(id, tag, payload)
    put(calls, id, call)
    try {
      if (allowed?.invoke() == false) throw DispatchDenied()
      if (!loss.isCompleted && socketRef?.send(frame) == true) return Sent(id, call)
    } catch (failure: Throwable) {
      take(calls, id)
      throw failure
    }
    take(calls, id)
    return null
  }

  private suspend fun <T> reply(sent: Sent<T>): T =
    try {
      withTimeoutOrNull(liveness.replyTimeoutMs + uploadMs(sent.call.chars)) { sent.call.reply.await() } ?: throw ReplyTimeout(sent.call.tag)
    } finally {
      if (take(calls, sent.id) != null && !loss.isCompleted) socketRef?.send(RpcFrames.interrupt(sent.id))
    }

  override fun onOpen() {
    heardAtMs = nowMs()
    if (socketRef != null) startConfig()
    opened.complete(Unit)
  }

  override fun onMessage(text: String) {
    val now = nowMs()
    heardAtMs = now
    if (probe.exchange(null)?.complete(true) == true) {
      val asked = pingAskedAtMs
      if (asked > 0L) pingRttMs = (now - asked).coerceAtLeast(1L)
    }
    val whole = joined(text) ?: return
    try {
      slicer.slice(whole, router)
    } catch (fault: RuntimeException) {
      socketRef?.cancel()
      end(SessionLoss("unreadable frame: ${fault.message}"))
    }
  }

  private fun joined(text: String): String? {
    val held = partList
    if (!text.startsWith(PART_MARK)) {
      partList = null
      val total = partsLength
      partsLength = 0
      arriving = null
      if (tooMuch) {
        tooMuch = false
        return null
      }
      if (held == null) return text
      val out = StringBuilder(total + text.length)
      for (i in held.indices) {
        val part = held[i]
        out.append(part, 1, part.length)
      }
      return out.append(text).toString()
    }
    val growing =
      held ?: ArrayList<String>(8).also {
        partList = it
        arriving = requestIdInHead(text)?.let { id -> streams.load()[id] }
      }
    arriving?.heardAtMs = heardAtMs
    growing.add(text)
    partsLength += text.length - 1
    if (!config.isCompleted && partsLength > MAX_AHEAD_CHARS) {
      dropAhead()
      growing.clear()
      partsLength = 0
      tooMuch = true
    }
    if (partsLength > MAX_PARTS_CHARS) {
      partList = null
      partsLength = 0
      arriving = null
      socketRef?.cancel()
      end(SessionLoss("a message too large to hold"))
    }
    return null
  }

  private fun requestIdInHead(text: String): String? {
    val limit = minOf(text.length, FRAME_HEAD_CHARS)
    val start = text.indexOf(REQUEST_ID)
    if (start < 0 || start >= limit) return null
    val valueStart = start + REQUEST_ID.length
    val valueEnd = text.indexOf('"', valueStart)
    if (valueEnd < 0 || valueEnd > limit) return null
    return text.substring(valueStart, valueEnd)
  }

  override fun onClosed(failure: Throwable?, httpCode: Int?) {
    refusedWith = httpCode
    end(SessionLoss(failure?.message ?: "closed by the host"))
    opened.complete(Unit)
  }

  private val router =
    object : FrameSink {
      override fun chunk(requestId: String, text: String, start: Int, end: Int) {
        val stream = streams.load()[requestId] ?: return
        stream.heardAtMs = heardAtMs
        stream.sink.chunk(text, start, end)
      }

      override fun exit(requestId: String, text: String, start: Int, end: Int) {
        val call = take(calls, requestId)
        val stream = if (call == null) take(streams, requestId) else null
        if (call == null && stream == null) return
        val r = exitReader
        r.reset(text, start, end)
        try {
          if (call != null) {
            completeCall(call, r)
          } else {
            val endState =
              RpcFrames.parseExitValue(
                r,
                onSuccess = { StreamEnd.Completed },
                onFailure = { streamEnd(it) },
              )
            stream?.sink?.ended(endState)
          }
        } finally {
          r.release()
        }
      }

      override fun defect(text: String, start: Int, end: Int) {
        socketRef?.cancel()
        end(SessionLoss("protocol defect: ${text.substring(start, end)}"))
      }
    }

  private fun <T> completeCall(call: Call<T>, r: JsonReader) {
    RpcFrames.parseExitValue(
      r,
      onSuccess = { valueReader ->
        try {
          call.reply.complete(call.parseSuccess(valueReader))
        } catch (fault: RuntimeException) {
          call.reply.completeExceptionally(fault)
        }
      },
      onFailure = { failure -> call.reply.completeExceptionally(RpcFailed(call.tag, failure)) },
    )
  }

  private fun streamEnd(failure: ExitResult.Failure): StreamEnd {
    val tags = failure.causes.mapNotNull { (it as? FailureCause.Fail)?.tag }
    val kind =
      when {
        FORBIDDEN in tags -> RefusalKind.Forbidden
        PROJECTION in tags -> RefusalKind.Projection
        else -> RefusalKind.Other
      }
    return StreamEnd.Refused(kind, tags.firstOrNull() ?: "stream failed", failure)
  }

  private fun end(reason: SessionLoss) {
    if (!loss.complete(reason)) return
    configWatch?.cancel()
    probe.exchange(null)?.complete(false)
    val lost = ConnectionLost(SessionEnd.Closed(TransportUnreachable(reason.reason), null))
    if (!config.isCompleted) config.completeExceptionally(lost)
    unclaimed?.cancel()
    ahead.store(emptyMap())
    later.close()
    for (call in calls.exchange(emptyMap()).values) call.reply.completeExceptionally(lost)
    for (stream in streams.exchange(emptyMap()).values) stream.sink.ended(StreamEnd.Lost)
  }

  private fun nextId(): String = requestIds.incrementAndFetch().toString()

  private fun <T> put(map: AtomicReference<Map<String, T>>, id: String, value: T) {
    while (true) {
      val current = map.load()
      if (map.compareAndSet(current, current + (id to value))) return
    }
  }

  private fun <T> take(map: AtomicReference<Map<String, T>>, id: String): T? {
    while (true) {
      val current = map.load()
      val value = current[id] ?: return null
      if (map.compareAndSet(current, current - id)) return value
    }
  }
}

private object ServerConfigFullKeys : KeyTable("serverConfigFull") {
  val environment = key("environment")
  val threadResumeCompletionMarker = key("threadResumeCompletionMarker")
  val shellResumeCompletionMarker = key("shellResumeCompletionMarker")
  val providers = key("providers")
  val settings = key("settings")
  val homeDirectory = key("homeDirectory")
  val scratchWorkspaceRoot = key("scratchWorkspaceRoot")
  val managedPolicy = key("managedPolicy")
  val newProjectsRoot = key("newProjectsRoot")
  val directEndpoints = key("directEndpoints")
}

private object ServerConfigKeys : KeyTable("serverConfig") {
  val environment = key("environment")
  val threadResumeCompletionMarker = key("threadResumeCompletionMarker")
  val shellResumeCompletionMarker = key("shellResumeCompletionMarker")
}

private object ServerEnvKeys : KeyTable("environment") {
  val environmentId = key("environmentId")
  val serverVersion = key("serverVersion")
  val databaseMigration = key("databaseMigration")
  val capabilities = key("capabilities")
}

private object ServerCapKeys : KeyTable("capabilities") {
  val wsAckWindow = key("wsAckWindow")
}

private object ConfigEventKeys : KeyTable("serverConfigEvent") {
  val type = key("type")
  val config = key("config")
  val payload = key("payload")
  val stamps = key("providerCheckStamps")
}

private fun ExitResult.Failure.isUnknownMethod(): Boolean = causes.any { it is FailureCause.Die && UNKNOWN_REQUEST_TAG in it.defect }

// Effect's RpcServer dies with this defect for a method the host does not have.
private const val UNKNOWN_REQUEST_TAG = "Unknown request tag"


private const val FORBIDDEN = "EnvironmentAuthorizationError"
private const val PROJECTION = "OrchestrationV2GetThreadProjectionError"
