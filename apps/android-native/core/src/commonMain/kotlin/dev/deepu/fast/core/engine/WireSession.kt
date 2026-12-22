package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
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
  }

  private class Call<T>(val tag: String, val reply: CompletableDeferred<T>, val parseSuccess: (JsonReader) -> T)

  private class Sent<T>(val id: String, val call: Call<T>)

  private val streams = AtomicReference<Map<String, Stream>>(emptyMap())
  private val calls = AtomicReference<Map<String, Call<*>>>(emptyMap())
  private val probe = AtomicReference<CompletableDeferred<Boolean>?>(null)
  private val requestIds = AtomicLong(0)
  private val opened = CompletableDeferred<Unit>()
  private val loss = CompletableDeferred<SessionLoss>()
  private val wakeLiveness = Channel<Unit>(Channel.CONFLATED)
  private val slicer = FrameSlicer()
  private val exitReader = JsonReader()
  private val configStarted = AtomicBoolean(false)
  @Volatile private var socketRef: WireSocket? = null
  private var watch: Job? = null

  @Volatile private var refusedWith: Int? = null
  @Volatile private var background = false
  @Volatile private var lastInboundMs = 0L
  @Volatile private var firstPingMs = NO_PING
  @Volatile private var lastPingMs = NO_PING
  @Volatile private var configDeadlineMs = Long.MAX_VALUE
  @Volatile private var lateWindow: Job? = null
  private val later = Channel<ServerInfo>(Channel.UNLIMITED)

  override val ended: Deferred<SessionLoss>
    get() = loss

  private val config = CompletableDeferred<ServerInfo>()

  override val info: Deferred<ServerInfo>
    get() = config

  override val laterConfigs: Flow<ServerInfo>
    get() = later.receiveAsFlow()

  override val commands: CommandPort = CommandPort { payload ->
    val sent = write(CommandWire.DISPATCH, payload) { it.skipValue() } ?: return@CommandPort NOT_SENT
    if (nowMs() - lastInboundMs >= liveness.actionProbeAfterMs) scope.launch { if (!probe(liveness.actionProbeMs)) stoppedAnswering() }
    scope.async(start = CoroutineStart.UNDISPATCHED) { dispatchOutcome { reply(sent) } }
  }

  companion object {
    private const val NO_PING = -1L
    private val NOT_SENT = CompletableDeferred<DispatchOutcome>(DispatchOutcome.NotSent)
    const val MAX_ACK_WINDOW = 32

    /**
     * Opens the socket and asks the host about itself in the same breath. [ackWindow] above 1 must
     * also be in [url] as `ackWindow`, and only for a host that advertises `wsAckWindow`.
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
        val code = session.refusedWith
        throw ConnectFailure(if (code == 401 || code == 403) ConnectFailureKind.Unauthorized else ConnectFailureKind.Unreachable)
      }
      session.startConfig()
      session.watch = scope.launch { session.watchLiveness() }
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
    configDeadlineMs = nowMs() + liveness.replyTimeoutMs
    if (configMemory?.streamUnsupported == true) startLegacyConfig() else startConfigStream()
  }

  private fun startConfigStream() {
    val memory = configMemory
    val offered = memory?.held()?.takeIf { it.cache.environmentId == memory.environmentId }
    val id = nextId()
    put(streams, id, Stream(id, ConfigSink(id, offered)))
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
        configDeadlineMs = Long.MAX_VALUE
        if (!config.complete(info)) {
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
    configDeadlineMs = Long.MAX_VALUE
    config.completeExceptionally(cause)
    later.close()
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
      configDeadlineMs = Long.MAX_VALUE
      if (cause != null) config.completeExceptionally(cause)
      else config.complete(sent.call.reply.getCompleted())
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
      val alive = socketRef?.send(RpcFrames.PING) == true && withTimeoutOrNull(timeoutMs) { mine.await() } == true
      probe.compareAndSet(mine, null)
      mine.complete(alive)
      return alive
    }
  }

  override fun setBackground(background: Boolean) {
    if (this.background == background) return
    this.background = background
    if (background) {
      firstPingMs = NO_PING
      lastPingMs = NO_PING
    } else {
      lastInboundMs = nowMs()
    }
    wakeLiveness.trySend(Unit)
  }

  override fun close() {
    socketRef?.close()
    end(SessionLoss("closed by the client"))
  }

  override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T =
    reply(write(tag, payload, read) ?: throw RequestNotSent(SessionEnd.Closed(TransportUnreachable("send refused"), null)))

  private fun <T> write(tag: String, payload: String, parseSuccess: (JsonReader) -> T): Sent<T>? {
    val id = nextId()
    val call = Call(tag, CompletableDeferred(), parseSuccess)
    put(calls, id, call)
    if (!loss.isCompleted && socketRef?.send(request(id, tag, payload)) == true) return Sent(id, call)
    take(calls, id)
    return null
  }

  private suspend fun <T> reply(sent: Sent<T>): T =
    try {
      withTimeoutOrNull(liveness.replyTimeoutMs) { sent.call.reply.await() } ?: throw ReplyTimeout(sent.call.tag)
    } finally {
      take(calls, sent.id)
    }

  override fun onOpen() {
    lastInboundMs = nowMs()
    if (socketRef != null) startConfig()
    opened.complete(Unit)
  }

  override fun onMessage(text: String) {
    lastInboundMs = nowMs()
    if (firstPingMs != NO_PING) {
      firstPingMs = NO_PING
      lastPingMs = NO_PING
      wakeLiveness.trySend(Unit)
    }
    probe.exchange(null)?.complete(true)
    try {
      slicer.slice(text, router)
    } catch (fault: RuntimeException) {
      socketRef?.cancel()
      end(SessionLoss("unreadable frame: ${fault.message}"))
    }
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
    watch?.cancel()
    wakeLiveness.close()
    probe.exchange(null)?.complete(false)
    val lost = ConnectionLost(SessionEnd.Closed(TransportUnreachable(reason.reason), null))
    configDeadlineMs = Long.MAX_VALUE
    if (!config.isCompleted) config.completeExceptionally(lost)
    lateWindow?.cancel()
    later.close()
    for (call in calls.exchange(emptyMap()).values) call.reply.completeExceptionally(lost)
    for (stream in streams.exchange(emptyMap()).values) stream.sink.ended(StreamEnd.Lost)
  }

  private fun stoppedAnswering() {
    if (loss.isCompleted) return
    socketRef?.cancel()
    end(SessionLoss("the host stopped answering"))
  }

  private suspend fun watchLiveness() {
    while (!loss.isCompleted) {
      val now = nowMs()
      val configAt = configDeadlineMs
      if (!config.isCompleted && now >= configAt) {
        configDeadlineMs = Long.MAX_VALUE
        config.completeExceptionally(ReplyTimeout(SubscribeWire.CONFIG_STREAM))
      }
      if (background) {
        val waitBg = if (!config.isCompleted && configAt != Long.MAX_VALUE) (configAt - now).coerceAtLeast(10) else null
        val closed = if (waitBg != null) withTimeoutOrNull(waitBg) { wakeLiveness.receiveCatching().isClosed } == true else wakeLiveness.receiveCatching().isClosed
        if (closed) return
        continue
      }
      val idle = now - lastInboundMs
      if (idle >= liveness.idleBeforePingMs && (lastPingMs == NO_PING || now - lastPingMs >= liveness.pingEveryMs)) {
        socketRef?.send(RpcFrames.PING)
        if (firstPingMs == NO_PING) firstPingMs = now
        lastPingMs = now
      }
      val firstPing = firstPingMs
      if (firstPing != NO_PING && now >= maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPing + liveness.pongGraceMs)) {
        stoppedAnswering()
        return
      }
      val nextPing = if (lastPingMs == NO_PING) lastInboundMs + liveness.idleBeforePingMs else lastPingMs + liveness.pingEveryMs
      val deadline = if (firstPing == NO_PING) Long.MAX_VALUE else maxOf(lastInboundMs + liveness.inboundTimeoutMs, firstPing + liveness.pongGraceMs)
      val nextWake = minOf(minOf(nextPing, deadline), if (!config.isCompleted) configDeadlineMs else Long.MAX_VALUE)
      val waitMs = (nextWake - nowMs()).coerceIn(10, liveness.idleBeforePingMs)
      withTimeoutOrNull(waitMs) { wakeLiveness.receiveCatching() }
    }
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
