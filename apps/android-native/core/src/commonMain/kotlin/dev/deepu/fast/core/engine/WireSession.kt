package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.WrongHost
import dev.deepu.fast.core.lane.wire.DirectEndpoint
import dev.deepu.fast.core.lane.wire.HostCapabilities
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
  private class Stream(val id: String, val sink: StreamSink) {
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
  @Volatile private var configStream: String? = null
  @Volatile private var lateWindow: Job? = null
  @Volatile private var unclaimed: Job? = null
  private var parts: StringBuilder? = null
  private var tooMuch = false
  @Volatile private var sawParts = false
  private var configAskedAtMs = 0L
  private val later = Channel<ServerInfo>(Channel.UNLIMITED)

  override val ended: Deferred<SessionLoss>
    get() = loss

  @Volatile
  override var heardAtMs = nowMs()
    private set

  @Volatile
  override var firstAnswerMs = 0L
    private set

  /**
   * What still has to be uploaded goes before a ping, and what is already on its way down goes before the answer. A host that
   * sends large messages in parts is heard with each of them, and a part takes about as long as the first answer did. An older
   * host is not heard before the whole message is here, which on a slow network can be many times that.
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  override val extraPatienceMs: Long
    get() {
      val uploading = uploadMs(calls.load().values.sumOf { it.chars })
      if (streams.load().values.none { !it.caughtUp }) return uploading
      val splits = sawParts || (config.isCompleted && !config.isCancelled && config.getCompleted().ackWindow != null)
      return uploading + if (splits) (2 * firstAnswerMs).coerceAtMost(WHOLE_MESSAGE_MOST_MS) else (40 * firstAnswerMs).coerceIn(WHOLE_MESSAGE_LEAST_MS, WHOLE_MESSAGE_MOST_MS)
    }

  private val config = CompletableDeferred<ServerInfo>()

  override val info: Deferred<ServerInfo>
    get() = config

  override val laterConfigs: Flow<ServerInfo>
    get() = later.receiveAsFlow()

  override val commands: CommandPort = CommandPort { payload ->
    val sent = write(CommandWire.DISPATCH, payload) { it.skipValue() } ?: return@CommandPort NOT_SENT
    scope.async(start = CoroutineStart.UNDISPATCHED) { dispatchOutcome { reply(sent) } }
  }

  companion object {
    private val NOT_SENT = CompletableDeferred<DispatchOutcome>(DispatchOutcome.NotSent)
    const val MAX_ACK_WINDOW = 32

    /** Added to a socket's address, asks the host to send a large message in parts, each marked but the last. A host that cannot ignores it. */
    const val FRAME_PARTS = "&frameParts=1"
    private const val PART_MARK = '\u001e'
    private const val MAX_PARTS_CHARS = 64 * 1024 * 1024
    internal const val MAX_AHEAD_CHARS = 4L * 1024 * 1024
    private const val UNCLAIMED_MS = 2_000L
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

    internal fun serverInfo(configJson: String): ServerInfo = readServerInfo(JsonReader(configJson))

    internal fun readConfig(r: JsonReader): ServerInfo {
      r.peek()
      val start = r.pos
      return try {
        readConfigSinglePass(r)
      } catch (failure: RuntimeException) {
        r.pos = start
        readServerInfo(r).also { it.config = Result.failure(failure) }
      }
    }

    private fun readConfigSinglePass(r: JsonReader): ServerInfo {
      if (!r.isObject()) throw WireFault("server config is not an object")
      var hasEnvironment = false
      var envId: String? = null
      var label: String? = null
      var build: String? = null
      var migration: Int? = null
      var threadMarker = false
      var shellMarker = false
      var ackWindow: Int? = null
      var capabilities: HostCapabilities? = null
      var providers: List<HostProvider>? = null
      var settings: HostSettings? = null
      var homeDirectory: String? = null
      var scratchWorkspaceRoot: String? = null
      var managedPolicy: HostPolicy? = null
      var newProjectsRoot: String? = null
      var directEndpoints: List<DirectEndpoint> = emptyList()
      r.beginObject()
      while (true) {
        val key = r.nextKey(SingleConfigKeys)
        if (key == JsonReader.END) break
        when (key) {
          SingleConfigKeys.environment -> {
            if (!r.isObject()) throw WireFault("server config without environment")
            hasEnvironment = true
            r.beginObject()
            while (true) {
              val ek = r.nextKey(SingleEnvKeys)
              if (ek == JsonReader.END) break
              when (ek) {
                SingleEnvKeys.environmentId -> envId = r.readString()
                SingleEnvKeys.label -> label = r.readString()
                SingleEnvKeys.serverVersion -> build = r.readString()
                SingleEnvKeys.databaseMigration -> migration = if (r.isNumber()) r.readLong().toInt() else null.also { r.skipValue() }
                SingleEnvKeys.capabilities -> {
                  if (!r.isObject()) throw WireFault("expected object")
                  var accessTokenRenewal: Boolean? = null
                  var attachmentUploads: Boolean? = null
                  var worktreeLaunchWithoutBaseRef: Boolean? = null
                  var threadSettlement: Boolean? = null
                  var threadSnooze: Boolean? = null
                  var threadForceStop: Boolean? = null
                  var commandOutputStreaming: Boolean? = null
                  r.beginObject()
                  while (true) {
                    val ck = r.nextKey(SingleCapKeys)
                    if (ck == JsonReader.END) break
                    when (ck) {
                      SingleCapKeys.wsAckWindow -> ackWindow = if (r.isNumber()) r.readLong().toInt() else null.also { r.skipValue() }
                      SingleCapKeys.accessTokenRenewal -> accessTokenRenewal = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.attachmentUploads -> attachmentUploads = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.worktreeLaunchWithoutBaseRef -> worktreeLaunchWithoutBaseRef = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.threadSettlement -> threadSettlement = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.threadSnooze -> threadSnooze = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.threadForceStop -> threadForceStop = if (r.readNull()) null else r.readBoolean()
                      SingleCapKeys.commandOutputStreaming -> commandOutputStreaming = if (r.readNull()) null else r.readBoolean()
                      else -> r.skipValue()
                    }
                  }
                  capabilities =
                    HostCapabilities(
                      accessTokenRenewal = accessTokenRenewal,
                      attachmentUploads = attachmentUploads,
                      worktreeLaunchWithoutBaseRef = worktreeLaunchWithoutBaseRef,
                      threadSettlement = threadSettlement,
                      threadSnooze = threadSnooze,
                      threadForceStop = threadForceStop,
                      commandOutputStreaming = commandOutputStreaming,
                    )
                }
                else -> r.skipValue()
              }
            }
          }
          SingleConfigKeys.threadResumeCompletionMarker -> threadMarker = if (r.isBoolean()) r.readBoolean() else false.also { r.skipValue() }
          SingleConfigKeys.shellResumeCompletionMarker -> shellMarker = if (r.isBoolean()) r.readBoolean() else false.also { r.skipValue() }
          SingleConfigKeys.providers -> {
            val list = ArrayList<HostProvider>(8)
            r.beginArray()
            while (r.nextElement()) if (r.isObject()) list.add(HostProvider.read(r)) else r.skipValue()
            providers = list
          }
          SingleConfigKeys.settings -> settings = HostSettings.read(r)
          SingleConfigKeys.homeDirectory -> homeDirectory = if (r.readNull()) null else r.readString()
          SingleConfigKeys.scratchWorkspaceRoot -> scratchWorkspaceRoot = if (r.readNull()) null else r.readString()
          SingleConfigKeys.managedPolicy -> managedPolicy = if (r.readNull()) null else HostPolicy.read(r)
          SingleConfigKeys.newProjectsRoot -> newProjectsRoot = if (r.readNull()) null else r.readString()
          SingleConfigKeys.directEndpoints -> {
            if (r.readNull()) {
              directEndpoints = emptyList()
            } else {
              val list = ArrayList<DirectEndpoint>(4)
              r.beginArray()
              while (r.nextElement()) if (r.isObject()) list.add(DirectEndpoint.read(r)) else r.skipValue()
              directEndpoints = list
            }
          }
          else -> r.skipValue()
        }
      }
      if (!hasEnvironment) throw WireFault("server config without environment")
      val version = build ?: throw WireFault("server config without a version")
      val info = ServerInfo(version, migration, threadMarker, shellMarker, ackWindow)
      info.environmentId = envId
      info.config =
        runCatching {
          val hostEnv =
            HostEnvironment(
              environmentId = EnvironmentId(envId ?: r.fail("missing HostEnvironment.environmentId")),
              label = label ?: r.fail("missing HostEnvironment.label"),
              serverVersion = version,
              capabilities = capabilities ?: r.fail("missing HostEnvironment.capabilities"),
            )
          HostConfig(
            environment = hostEnv,
            providers = providers ?: r.fail("missing HostConfig.providers"),
            settings = settings ?: r.fail("missing HostConfig.settings"),
            homeDirectory = homeDirectory,
            scratchWorkspaceRoot = scratchWorkspaceRoot,
            managedPolicy = managedPolicy,
            newProjectsRoot = newProjectsRoot,
            directEndpoints = directEndpoints,
          )
        }
      return info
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
      r.beginObject()
      while (true) {
        val key = r.nextKey(ServerConfigKeys)
        if (key == JsonReader.END) break
        when (key) {
          ServerConfigKeys.environment -> {
            if (!r.isObject()) throw WireFault("server config without environment")
            hasEnvironment = true
            r.beginObject()
            while (true) {
              val ek = r.nextKey(ServerEnvKeys)
              if (ek == JsonReader.END) break
              when (ek) {
                ServerEnvKeys.environmentId -> envId = if (r.isString()) r.readString() else null.also { r.skipValue() }
                ServerEnvKeys.serverVersion -> build = if (r.isString()) r.readString() else null.also { r.skipValue() }
                ServerEnvKeys.databaseMigration -> migration = if (r.isNumber()) r.readLong().toInt() else null.also { r.skipValue() }
                ServerEnvKeys.capabilities -> {
                  if (r.isObject()) {
                    r.beginObject()
                    while (true) {
                      val ck = r.nextKey(ServerCapKeys)
                      if (ck == JsonReader.END) break
                      when (ck) {
                        ServerCapKeys.wsAckWindow -> ackWindow = if (r.isNumber()) r.readLong().toInt() else null.also { r.skipValue() }
                        else -> r.skipValue()
                      }
                    }
                  } else {
                    r.skipValue()
                  }
                }
                else -> r.skipValue()
              }
            }
          }
          ServerConfigKeys.threadResumeCompletionMarker -> threadMarker = if (r.isBoolean()) r.readBoolean() else false.also { r.skipValue() }
          ServerConfigKeys.shellResumeCompletionMarker -> shellMarker = if (r.isBoolean()) r.readBoolean() else false.also { r.skipValue() }
          else -> r.skipValue()
        }
      }
      if (!hasEnvironment) throw WireFault("server config without environment")
      return ServerInfo(
        build = build ?: throw WireFault("server config without a version"),
        migration = migration,
        threadMarker = threadMarker,
        shellMarker = shellMarker,
        ackWindow = ackWindow,
      ).also { it.environmentId = envId }
    }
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
    val offered = memory?.held()?.takeIf { it.cache.environmentId == memory.environmentId }
    val id = nextId()
    configStream = id
    put(streams, id, Stream(id, ConfigSink(id, offered)).also { it.caughtUp = true })
    val sent = !loss.isCompleted && socketRef?.send(request(id, SubscribeWire.CONFIG_STREAM, SubscribeWire.config(offered?.cache?.digest))) == true
    if (!sent && take(streams, id) != null) failConfig(RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))
  }

  private inner class ConfigSink(private val id: String, private val offered: HeldConfig?) : StreamSink {
    private var first: ServerInfo? = null

    override fun chunk(text: String, start: Int, end: Int) {
      val known = first
      if (known == null) {
        val info =
          try {
            readConfigEvent(text, start, end, offered) ?: throw WireFault("unexpected server config event")
          } catch (fault: RuntimeException) {
            stopConfigStream(id)
            failConfig(fault)
            return
          }
        if (!settle(info)) {
          stopConfigStream(id)
          return
        }
        first = info
        lateWindow = scope.launch {
          delay(LATE_DISCOVERY_MS)
          stopConfigStream(id)
        }
      } else {
        val update =
          try {
            readConfigEvent(text, start, end, null)
          } catch (_: RuntimeException) {
            null
          }
        if (update != null && !update.unchanged && update.environmentId == known.environmentId) later.trySend(update)
      }
      streams.load()[id]?.let(::acknowledge)
    }

    override fun ended(end: StreamEnd) {
      if (first != null) {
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
    put(streams, asked.id, Stream(asked.id, asked))
    if (socketRef?.send(request(asked.id, ask.tag, ask.payload)) != true) forget(asked)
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
    val handle = Handle(stream ?: Stream(asked.id, asked))
    asked.handTo(sink)
    return handle
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun startLegacyConfig() {
    val sent = write(SubscribeWire.CONFIG, "{}", ::readConfig)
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
  private fun readConfigEvent(text: String, start: Int, end: Int, offered: HeldConfig?): ServerInfo? {
    val r = JsonReader(text, start, end)
    r.beginArray()
    if (!r.nextElement()) throw WireFault("empty server config chunk")
    if (!r.isObject()) throw WireFault("server config event is not an object")
    var type: String? = null
    var configStart = -1
    var configEnd = -1
    r.beginObject()
    while (true) {
      val key = r.nextKey(ConfigEventKeys)
      if (key == JsonReader.END) break
      when (key) {
        ConfigEventKeys.type -> type = if (r.isString()) r.readString() else null.also { r.skipValue() }
        ConfigEventKeys.config -> {
          r.peek()
          configStart = r.pos
          r.skipValue()
          configEnd = r.pos
        }
        else -> r.skipValue()
      }
    }
    return when (type) {
      "snapshotUnchanged" -> {
        if (offered == null) throw WireFault("unexpected snapshotUnchanged")
        offered.cache.toUnchangedInfo(offered.facts)
      }
      "snapshot", "compactSnapshot" -> {
        if (configStart < 0 || configEnd < configStart) throw WireFault("server config event missing config")
        r.reset(text, configStart, configEnd)
        readConfig(r).also { info ->
          if (configMemory != null && info.config?.isSuccess == true) info.digest = ConfigDigest.ofConfigJson(text, configStart, configEnd, compact = type == "compactSnapshot")
        }
      }
      else -> null
    }
  }

  override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
    takeOver(tag, payload, sink)?.let { return it }
    val stream = Stream(nextId(), sink)
    put(streams, stream.id, stream)
    val sent = !loss.isCompleted && socketRef?.send(request(stream.id, tag, payload)) == true
    if (!sent && take(streams, stream.id) != null) sink.ended(StreamEnd.Lost)
    return Handle(stream)
  }

  private fun acknowledge(stream: Stream) {
    if ((ackWindow == 1 || stream.received.incrementAndFetch() % ackWindow == 0) && !loss.isCompleted) socketRef?.send(stream.ackFrame)
  }

  private inner class Handle(private val stream: Stream) : StreamHandle {
    override fun ack() = acknowledge(stream)

    override fun caughtUp() {
      stream.caughtUp = true
    }

    override fun cancel() {
      if (take(streams, stream.id) != null && !loss.isCompleted) socketRef?.send(RpcFrames.interrupt(stream.id))
    }
  }

  /** One ping is out at a time. A caller that arrives while it is waits for the same answer. */
  override suspend fun probe(timeoutMs: Long): Boolean {
    while (true) {
      if (loss.isCompleted) return false
      val shared = probe.load()
      if (shared != null) return withTimeoutOrNull(timeoutMs) { shared.await() } == true
      val mine = CompletableDeferred<Boolean>()
      if (!probe.compareAndSet(null, mine)) continue
      var alive = false
      try {
        alive = socketRef?.send(RpcFrames.PING) == true && withTimeoutOrNull(timeoutMs) { mine.await() } == true
      } finally {
        probe.compareAndSet(mine, null)
        mine.complete(alive)
      }
      return alive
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
    reply(write(tag, payload, read) ?: throw RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))

  private fun <T> write(tag: String, payload: String, parseSuccess: (JsonReader) -> T): Sent<T>? {
    val id = nextId()
    val call = Call(tag, CompletableDeferred(), payload.length, parseSuccess)
    put(calls, id, call)
    if (!loss.isCompleted && socketRef?.send(request(id, tag, payload)) == true) return Sent(id, call)
    take(calls, id)
    return null
  }

  private suspend fun <T> reply(sent: Sent<T>): T =
    try {
      withTimeoutOrNull(liveness.replyTimeoutMs + uploadMs(sent.call.chars)) { sent.call.reply.await() } ?: throw ReplyTimeout(sent.call.tag)
    } finally {
      take(calls, sent.id)
    }

  override fun onOpen() {
    heardAtMs = nowMs()
    if (socketRef != null) startConfig()
    opened.complete(Unit)
  }

  override fun onMessage(text: String) {
    heardAtMs = nowMs()
    probe.exchange(null)?.complete(true)
    val whole = joined(text) ?: return
    try {
      slicer.slice(whole, router)
    } catch (fault: RuntimeException) {
      socketRef?.cancel()
      end(SessionLoss("unreadable frame: ${fault.message}"))
    }
  }

  /** The whole message [text] completes, or null while parts of it are still to come. */
  private fun joined(text: String): String? {
    val held = parts
    if (!text.startsWith(PART_MARK)) {
      parts = null
      if (tooMuch) {
        tooMuch = false
        return null
      }
      return held?.append(text)?.toString() ?: text
    }
    sawParts = true
    val growing = held ?: StringBuilder().also { parts = it }
    growing.append(text, 1, text.length)
    if (!config.isCompleted && growing.length > MAX_AHEAD_CHARS) {
      dropAhead()
      growing.clear()
      tooMuch = true
    }
    if (growing.length > MAX_PARTS_CHARS) {
      parts = null
      socketRef?.cancel()
      end(SessionLoss("a message too large to hold"))
    }
    return null
  }

  override fun onClosed(failure: Throwable?, httpCode: Int?) {
    refusedWith = httpCode
    end(SessionLoss(failure?.message ?: "closed by the host"))
    opened.complete(Unit)
  }

  private val router =
    object : FrameSink {
      override fun chunk(requestId: String, text: String, start: Int, end: Int) {
        streams.load()[requestId]?.sink?.chunk(text, start, end)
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

      override fun ping() = Unit

      override fun pong() = Unit

      override fun eof() = Unit

      override fun unknown() = Unit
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
    lateWindow?.cancel()
    unclaimed?.cancel()
    ahead.store(emptyMap())
    later.close()
    for (call in calls.exchange(emptyMap()).values) call.reply.completeExceptionally(lost)
    for (stream in streams.exchange(emptyMap()).values) stream.sink.ended(StreamEnd.Lost)
  }

  private fun nextId(): String = requestIds.incrementAndFetch().toString()

  private fun request(id: String, tag: String, payload: String): String =
    buildString(payload.length + tag.length + 64) {
      append("{\"_tag\":\"Request\",\"id\":\"").append(id).append("\",\"tag\":\"").append(tag).append("\",\"payload\":").append(payload).append(",\"headers\":[]}")
    }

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

private object SingleConfigKeys : KeyTable("serverConfig") {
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

private object SingleEnvKeys : KeyTable("environment") {
  val environmentId = key("environmentId")
  val label = key("label")
  val serverVersion = key("serverVersion")
  val databaseMigration = key("databaseMigration")
  val capabilities = key("capabilities")
}

private object SingleCapKeys : KeyTable("capabilities") {
  val wsAckWindow = key("wsAckWindow")
  val accessTokenRenewal = key("accessTokenRenewal")
  val attachmentUploads = key("attachmentUploads")
  val worktreeLaunchWithoutBaseRef = key("worktreeLaunchWithoutBaseRef")
  val threadSettlement = key("threadSettlement")
  val threadSnooze = key("threadSnooze")
  val threadForceStop = key("threadForceStop")
  val commandOutputStreaming = key("commandOutputStreaming")
}

private object ConfigEventKeys : KeyTable("serverConfigEvent") {
  val type = key("type")
  val config = key("config")
}

private fun ExitResult.Failure.isUnknownMethod(): Boolean = causes.any { it is FailureCause.Die && UNKNOWN_REQUEST_TAG in it.defect }

// Effect's RpcServer dies with this defect for a method the host does not have.
private const val UNKNOWN_REQUEST_TAG = "Unknown request tag"

// Upstream caps late discovery at its 3 s Tailscale probe (DirectEndpoints.TAILSCALE_ENDPOINT_TIMEOUT).
private const val LATE_DISCOVERY_MS = 4_000L

private const val FORBIDDEN = "EnvironmentAuthorizationError"
private const val PROJECTION = "OrchestrationV2GetThreadProjectionError"
