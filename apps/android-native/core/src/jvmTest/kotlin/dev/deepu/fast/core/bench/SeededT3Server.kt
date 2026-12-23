package dev.deepu.fast.core.bench

import dev.deepu.fast.core.engine.ConfigDigest
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class ServerStats(
  val wsUpgrades: Long,
  val httpRequests: Long,
  val subscribeShellCalls: Long,
  val subscribeThreadCalls: Long,
  val dispatchCommandCalls: Long,
  val getOlderSettledCalls: Long,
  val getTurnItemCalls: Long,
  val ackFrames: Long,
  val pingFrames: Long,
  val interruptFrames: Long,
  val rawDecodedWsTxBytes: Long,
  val rawDecodedHttpTxBytes: Long,
  val compressedWsTxBytes: Long,
  val wsTxFrameHeaderBytes: Long,
  val deflateNegotiatedCount: Long,
  val configRpcs: Long,
  val configTxBytes: Long,
  val configRxBytes: Long,
  val configDecodedBytes: Long,
  val visitCommands: Long,
  val chunkFrames: Long,
  val expectedAcks: Long,
  val unackedOnInterrupt: Long,
  val ackGaps: List<String>,
  val ackWindows: List<Int>,
  val subscribes: List<SubscribeRecord>,
)

/** One subscribe as the server read it: the stream, the raw payload text, and the flags it carried. */
data class SubscribeRecord(val stream: String, val payload: String, val flags: Set<String>, val snapshotForm: Set<String>?, val thread: String?, val markerOnly: Boolean)

private fun frameBytes(payloadSize: Int, masked: Boolean): Long =
  (2 + (if (payloadSize <= 125) 0 else if (payloadSize <= 65535) 2 else 8) + (if (masked) 4 else 0) + payloadSize).toLong()

class SeededT3Server(
  @Volatile var simulateHostLatency: Boolean = false,
  val environmentId: String = "env-bench-1",
  /** How long the host works on a whole thread before it answers. Null keeps the calibrated default for the forms asked for. */
  private val threadSnapshotMs: Long? = null,
) : AutoCloseable {
  private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  val port: Int = serverSocket.localPort

  private val running = AtomicBoolean(true)
  private val connections = CopyOnWriteArrayList<Socket>()
  private val framesInHand = AtomicLong(0)
  @Volatile private var lastFrameAtNs = System.nanoTime()
  private val activeThreadStreams = CopyOnWriteArrayList<ActiveThreadStream>()

  private class ActiveThreadStream(
    val threadId: String,
    val requestId: String,
    val textDeltas: Boolean,
    val send: (List<JsonElement>) -> Unit,
  )

  private val wsUpgrades = AtomicLong(0)
  private val httpRequests = AtomicLong(0)
  private val subscribeShellCalls = AtomicLong(0)
  private val subscribeThreadCalls = AtomicLong(0)
  private val dispatchCommandCalls = AtomicLong(0)
  private val getOlderSettledCalls = AtomicLong(0)
  private val getTurnItemCalls = AtomicLong(0)
  private val ackFrames = AtomicLong(0)
  private val pingFrames = AtomicLong(0)
  private val interruptFrames = AtomicLong(0)
  private val rawDecodedWsTxBytes = AtomicLong(0)
  private val rawDecodedHttpTxBytes = AtomicLong(0)
  private val compressedWsTxBytes = AtomicLong(0)
  private val wsTxFrameHeaderBytes = AtomicLong(0)
  private val deflateNegotiatedCount = AtomicLong(0)
  private val configRpcs = AtomicLong(0)
  private val configTxBytes = AtomicLong(0)
  private val configRxBytes = AtomicLong(0)
  private val configDecodedBytes = AtomicLong(0)
  private val visitCommands = AtomicLong(0)
  private val chunkFrames = AtomicLong(0)
  private val streamChunks = ConcurrentHashMap<String, AtomicLong>()
  private val streamAcks = ConcurrentHashMap<String, AtomicLong>()
  private val streamTags = ConcurrentHashMap<String, String>()
  private val interruptedStreams = ConcurrentHashMap.newKeySet<String>()
  private val closedSockets = ConcurrentHashMap.newKeySet<Long>()
  private val socketWindows = ConcurrentHashMap<Long, Int>()
  private val windowsSinceReset = CopyOnWriteArrayList<Int>()
  @Volatile private var acksAtReset = 0L
  @Volatile private var inFlightAtReset = 0L
  private val socketIds = AtomicLong(0)
  private val subscribes = CopyOnWriteArrayList<SubscribeRecord>()

  /** Optional full config reply used by realistic-config benchmarks; null uses the compact bench stub. */
  @Volatile var customConfig: ((JsonObject) -> JsonObject)? = null
  /** Whether this server simulates upstream compactSnapshot / providerCatalogDigests shaping on subscribeServerConfig. */
  @Volatile var customConfigStream: ((JsonObject) -> JsonObject)? = null
  /** The `wsAckWindow` that `server.getConfig` advertises; null advertises none. */
  @Volatile var advertisedAckWindow: Int? = null
  val serverVersion = "0.1.17"
  val databaseMigration = 42

  val projects = LinkedHashMap<String, JsonObject>()
  val activeThreads = LinkedHashMap<String, JsonObject>()
  val archivedThreads = LinkedHashMap<String, JsonObject>()
  val threadData = LinkedHashMap<String, SeededThread>()

  @Volatile var appSequence: Long = 1000L
  private val shellChangeLog = ArrayList<Pair<Long, String>>()
  @Volatile var changeLogMinSequence: Long = 1000L

  class SeededThread(
    val id: String,
    val projectId: String,
    val title: String,
    var sequence: Long,
    val runs: MutableList<JsonObject>,
    val messages: MutableList<JsonObject>,
    val subagents: MutableList<JsonObject>,
    val runtimeRequests: MutableList<JsonObject>,
    val turnItems: MutableList<JsonObject>,
    val eventLog: MutableList<Pair<Long, JsonObject>>,
    var updatedAt: String,
    var lastVisitedAt: String? = null,
  ) {
    val deferredCursors = ConcurrentHashMap<String, List<JsonObject>>()
  }

  init {
    seedHeavyDataset()
  }

  private val acceptThread =
    thread(isDaemon = true, name = "seeded-t3-accept-$port") {
      while (running.get()) {
        val sock =
          try {
            serverSocket.accept()
          } catch (_: Exception) {
            break
          }
        sock.tcpNoDelay = true
        connections.add(sock)
        thread(isDaemon = true, name = "seeded-t3-conn-${sock.port}") {
          try {
            handleConnection(sock)
          } catch (_: Exception) {
          } finally {
            runCatching { sock.close() }
            connections.remove(sock)
          }
        }
      }
    }

  private fun deliveredAcks(key: String): Long = (streamChunks[key]?.get() ?: 0L) / (socketWindows[key.substringBefore('/').toLong()] ?: 1)

  private fun owedAcks(key: String): Long {
    val delivered = deliveredAcks(key)
    val acked = streamAcks[key]?.get() ?: 0L
    return if (endedEarly(key)) acked.coerceIn((delivered - 1).coerceAtLeast(0L), delivered) else delivered
  }

  private fun streamKeys(): Set<String> = streamChunks.keys + streamAcks.keys

  private fun endedEarly(key: String): Boolean = key in interruptedStreams || key.substringBefore('/').toLong() in closedSockets

  private fun inFlightAtInterrupt(): Long = streamKeys().sumOf { if (endedEarly(it)) deliveredAcks(it) - owedAcks(it) else 0L }

  fun acksSettled(): Boolean {
    var expected = -acksAtReset
    for (key in streamChunks.keys) expected += owedAcks(key)
    for (key in streamAcks.keys) if (!streamChunks.containsKey(key)) expected += owedAcks(key)
    return ackFrames.get() >= expected
  }

  fun awaitIdle(quietMs: Long = 250) {
    val deadline = System.nanoTime() + 15_000_000_000L
    while (framesInHand.get() > 0 || System.nanoTime() - lastFrameAtNs < quietMs * 1_000_000) {
      check(System.nanoTime() < deadline) { "the server is still busy: ${framesInHand.get()} frames in hand" }
      Thread.sleep(5)
    }
  }

  fun resetStats() {
    acksAtReset = streamAcks.values.sumOf { it.get() }
    inFlightAtReset = inFlightAtInterrupt()
    wsUpgrades.set(0)
    httpRequests.set(0)
    subscribeShellCalls.set(0)
    subscribeThreadCalls.set(0)
    dispatchCommandCalls.set(0)
    getOlderSettledCalls.set(0)
    getTurnItemCalls.set(0)
    ackFrames.set(0)
    pingFrames.set(0)
    interruptFrames.set(0)
    rawDecodedWsTxBytes.set(0)
    rawDecodedHttpTxBytes.set(0)
    compressedWsTxBytes.set(0)
    wsTxFrameHeaderBytes.set(0)
    deflateNegotiatedCount.set(0)
    configRpcs.set(0)
    configTxBytes.set(0)
    configRxBytes.set(0)
    configDecodedBytes.set(0)
    visitCommands.set(0)
    chunkFrames.set(0)
    windowsSinceReset.clear()
    subscribes.clear()
  }

  fun stats(): ServerStats =
    ServerStats(
      wsUpgrades = wsUpgrades.get(),
      httpRequests = httpRequests.get(),
      subscribeShellCalls = subscribeShellCalls.get(),
      subscribeThreadCalls = subscribeThreadCalls.get(),
      dispatchCommandCalls = dispatchCommandCalls.get(),
      getOlderSettledCalls = getOlderSettledCalls.get(),
      getTurnItemCalls = getTurnItemCalls.get(),
      ackFrames = ackFrames.get(),
      pingFrames = pingFrames.get(),
      interruptFrames = interruptFrames.get(),
      rawDecodedWsTxBytes = rawDecodedWsTxBytes.get(),
      rawDecodedHttpTxBytes = rawDecodedHttpTxBytes.get(),
      compressedWsTxBytes = compressedWsTxBytes.get(),
      wsTxFrameHeaderBytes = wsTxFrameHeaderBytes.get(),
      deflateNegotiatedCount = deflateNegotiatedCount.get(),
      configRpcs = configRpcs.get(),
      configTxBytes = configTxBytes.get(),
      configRxBytes = configRxBytes.get(),
      configDecodedBytes = configDecodedBytes.get(),
      visitCommands = visitCommands.get(),
      chunkFrames = chunkFrames.get(),
      expectedAcks = streamKeys().sumOf { owedAcks(it) } - acksAtReset,
      unackedOnInterrupt = inFlightAtInterrupt() - inFlightAtReset,
      ackGaps =
        streamKeys().mapNotNull { key ->
          val acked = streamAcks[key]?.get() ?: 0L
          if (acked == owedAcks(key)) null else "${streamTags[key]} $key: $acked acks for ${streamChunks[key]?.get()} chunks"
        },
      ackWindows = windowsSinceReset.toList(),
      subscribes = subscribes.toList(),
    )

  fun simulateServerRestart() {
    synchronized(this) {
      shellChangeLog.clear()
      changeLogMinSequence = Long.MAX_VALUE
    }
  }

  /** Events up to now can no longer be replayed to [threadId], as after the host pruned them. */
  fun forgetEvents(threadId: String) {
    synchronized(this) { threadData.getValue(threadId).eventLog.clear() }
  }

  fun mutateShell(count: Int, sentinelPrefix: String = "Delta"): Long {
    synchronized(this) {
      val ids = activeThreads.keys.filter { !it.startsWith("sub-") && !it.startsWith("settled-") }.take(count)
      for ((i, id) in ids.withIndex()) {
        appSequence++
        val existing = activeThreads[id] ?: continue
        val now = isoAt(1_765_800_000_000L + appSequence * 1000L)
        val updated =
          JsonObject(
            existing +
              mapOf(
                "title" to JsonPrimitive("$sentinelPrefix #$i seq=$appSequence"),
                "updatedAt" to JsonPrimitive(now),
                "latestRunCompletedAt" to JsonPrimitive(now),
                "lastVisitedAt" to JsonPrimitive(UNREAD_VISIT),
              )
          )
        activeThreads[id] = updated
        shellChangeLog.add(appSequence to id)
      }
      return appSequence
    }
  }

  internal fun addDeriveFixture(): SeededThread =
    synchronized(this) {
      buildSeededThread(DERIVE_THREAD, "proj-3", "Derive fixture", turns = 300, toolsPerTurn = 7, reasoningPerTurn = 1, reasoningBytes = 400, subagentsPerTurn = 0, lastTurnHeavy = false)
        .also { threadData[it.id] = it }
    }

  internal fun appendToolItem(threadId: String): JsonObject =
    synchronized(this) {
      val t = threadData[threadId] ?: error("unknown thread $threadId")
      val ord = (t.turnItems.last().long("ordinal") ?: 0L) + 1L
      val runId = t.runs.last().string("id")!!
      val ts = isoAt(1_765_800_000_000L + (++appSequence) * 1000L)
      val item = makeCommandItem("$threadId-cmd-appended-$ord", t.id, runId, "rg -n 'appended_$ord' apps/server/src", ord, ts)
      t.turnItems.add(item)
      t.sequence = appSequence
      wrapEvent(appSequence, "turn-item.updated", t.id, ts, item).also { t.eventLog.add(appSequence to it) }
    }

  fun mutateThread(threadId: String, turns: Int, toolsPerTurn: Int, sentinel: String, addApproval: Boolean = false): Long {
    synchronized(this) {
      val t = threadData[threadId] ?: error("unknown thread $threadId")
      var ord = (t.turnItems.lastOrNull()?.long("ordinal") ?: 0L) + 1L
      val newEvents = ArrayList<JsonElement>()
      val startEventCount = t.eventLog.size
      for (turn in 0 until turns) {
        val runIdx = t.runs.size + 1
        val runId = "$threadId-run-$runIdx"
        val ts = isoAt(1_765_800_000_000L + (++appSequence) * 1000L)
        val runStatus = if (addApproval && turn == turns - 1) "waiting" else "completed"
        val run = makeRun(runId, t.id, runIdx.toLong(), runStatus, ts, "$threadId-um-$runIdx")
        t.runs.add(run)
        t.sequence = appSequence
        t.eventLog.add(appSequence to wrapEvent(appSequence, "run.created", t.id, ts, run))

        val userMsgId = "$threadId-um-$runIdx"
        val userText = "Follow up turn $turn for $sentinel"
        val userMsg = makeMessage(userMsgId, t.id, runId, "user", userText, false, ts)
        t.messages.add(userMsg)
        appSequence++
        t.sequence = appSequence
        t.eventLog.add(appSequence to wrapEvent(appSequence, "message.updated", t.id, ts, userMsg))

        val userItem = makeUserItem("$threadId-ui-$runIdx", t.id, runId, userMsgId, userText, ord++, ts)
        t.turnItems.add(userItem)
        appSequence++
        t.sequence = appSequence
        t.eventLog.add(appSequence to wrapEvent(appSequence, "turn-item.updated", t.id, ts, userItem))

        for (k in 0 until toolsPerTurn) {
          val cmdItem = makeCommandItem("$threadId-cmd-$runIdx-$k", t.id, runId, "rg -n 'pattern_$k' apps/server/src", ord++, ts)
          t.turnItems.add(cmdItem)
          appSequence++
          t.sequence = appSequence
          t.eventLog.add(appSequence to wrapEvent(appSequence, "turn-item.updated", t.id, ts, cmdItem))
        }

        if (addApproval && turn == turns - 1) {
          val reqId = "$threadId-req-$runIdx"
          val req = makeApprovalRequest(reqId, t.id, runId, ts)
          t.runtimeRequests.add(req)
          appSequence++
          t.sequence = appSequence
          t.eventLog.add(appSequence to wrapEvent(appSequence, "runtime-request.updated", t.id, ts, req))

          val reqItem = makeApprovalItem("$threadId-req-item-$runIdx", t.id, runId, reqId, ord++, ts)
          t.turnItems.add(reqItem)
          appSequence++
          t.sequence = appSequence
          t.eventLog.add(appSequence to wrapEvent(appSequence, "turn-item.updated", t.id, ts, reqItem))
        } else {
          val asstMsgId = "$threadId-am-$runIdx"
          val asstText = if (turn == turns - 1) "Completed analysis for $sentinel. Verified all invariants and updated state." else "Step $turn done for $sentinel."
          val asstMsg = makeMessage(asstMsgId, t.id, runId, "assistant", asstText, false, ts)
          t.messages.add(asstMsg)
          appSequence++
          t.sequence = appSequence
          t.eventLog.add(appSequence to wrapEvent(appSequence, "message.updated", t.id, ts, asstMsg))

          val asstItem = makeAssistantItem("$threadId-ai-$runIdx", t.id, runId, asstMsgId, asstText, ord++, ts)
          t.turnItems.add(asstItem)
          appSequence++
          t.sequence = appSequence
          t.eventLog.add(appSequence to wrapEvent(appSequence, "turn-item.updated", t.id, ts, asstItem))
        }
        t.updatedAt = ts
      }
      activeThreads[threadId]?.let { existing ->
        val latest = t.updatedAt
        val patched =
          JsonObject(
            existing +
              mapOf(
                "updatedAt" to JsonPrimitive(latest),
                "itemCount" to JsonPrimitive(t.turnItems.size),
                "visibleItemCount" to JsonPrimitive(t.turnItems.size),
                "latestRunId" to JsonPrimitive(t.runs.last().string("id")!!),
                "latestRunCompletedAt" to JsonPrimitive(latest),
                "lastVisitedAt" to JsonPrimitive(UNREAD_VISIT),
                "status" to JsonPrimitive(if (addApproval) "waiting" else "idle"),
                "pendingRuntimeRequest" to
                  if (addApproval) {
                    JsonObject(
                      mapOf(
                        "id" to JsonPrimitive(t.runtimeRequests.last().string("id")!!),
                        "kind" to JsonPrimitive("command"),
                        "createdAt" to JsonPrimitive(latest),
                      )
                    )
                  } else JsonNull,
              )
          )
        activeThreads[threadId] = patched
        shellChangeLog.add(appSequence to threadId)
      }
      for (idx in startEventCount until t.eventLog.size) newEvents.add(t.eventLog[idx].second)
      val seqOut = t.sequence
      if (newEvents.isNotEmpty()) {
        for (sub in activeThreadStreams) {
          if (sub.threadId == threadId) runCatching { sub.send(newEvents) }
        }
      }
      return seqOut
    }
  }

  private fun serverConfig(): JsonObject {
    val environment = mapOf<String, JsonElement>(
      "environmentId" to JsonPrimitive(environmentId),
      "label" to JsonPrimitive("Bench host"),
      "serverVersion" to JsonPrimitive(serverVersion),
      "databaseMigration" to JsonPrimitive(databaseMigration),
      "capabilities" to JsonObject(advertisedAckWindow?.let { mapOf("wsAckWindow" to JsonPrimitive(it)) } ?: emptyMap()),
    )
    return JsonObject(
      mapOf(
        "environment" to JsonObject(environment),
        "providers" to JsonArray(emptyList()),
        "settings" to JsonObject(emptyMap()),
        "threadResumeCompletionMarker" to JsonPrimitive(true),
        "shellResumeCompletionMarker" to JsonPrimitive(true),
      )
    )
  }

  private fun flagsOf(payload: JsonObject): Set<String> =
    payload.entries.filter { (_, value) -> (value as? JsonPrimitive)?.content == "true" }.mapTo(LinkedHashSet()) { it.key }

  private fun isMarkerOnly(values: List<JsonElement>): Boolean = values.size == 1 && (values[0] as? JsonObject)?.string("kind") == "synchronized"

  private fun snapshotForm(values: List<JsonElement>): Set<String>? {
    val snapshot = values.firstOrNull { (it as? JsonObject)?.string("kind") == "snapshot" } as? JsonObject ?: return null
    val form = LinkedHashSet<String>()
    if (snapshot.bool("compactShell") == true) form += "compactShell"
    if (snapshot["ids"] != null && snapshot.obj("projection") == null) form += "compactIds"
    if (snapshot["ids"] != null && snapshot.obj("projection") != null) form += "acceptCompactIds"
    if (snapshot.bool("turnItemsOmitLocalVisible") == true) form += "acceptCompactTurnItems"
    if (snapshot.toString().contains("\"textOmitted\":true")) form += "acceptDedupedBodies"
    return form
  }

  internal fun observe(threadId: String, textDeltas: Boolean, sink: (List<JsonElement>) -> Unit): AutoCloseable {
    val stream = ActiveThreadStream(threadId, "observer", textDeltas, sink)
    activeThreadStreams.add(stream)
    return AutoCloseable { activeThreadStreams.remove(stream) }
  }

  /** Every thread a client marked as read since the server started. */
  internal val visited: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  internal fun recordVisit(command: JsonObject) {
    val threadId = command.string("threadId") ?: return
    val visitedAt = command.string("visitedAt") ?: return
    synchronized(this) {
      visited += threadId
      val t = threadData[threadId]
      val row = activeThreads[threadId]
      if (row != null && (row.string("lastVisitedAt") ?: "") < visitedAt) {
        appSequence++
        activeThreads[threadId] = JsonObject(row + ("lastVisitedAt" to JsonPrimitive(visitedAt)))
        shellChangeLog.add(appSequence to threadId)
        if (t != null) {
          t.lastVisitedAt = visitedAt
          t.sequence = appSequence
          val event = wrapEvent(appSequence, "thread.visit-recorded", t.id, visitedAt, JsonObject(mapOf("lastVisitedAt" to JsonPrimitive(visitedAt))))
          t.eventLog.add(appSequence to event)
          for (sub in activeThreadStreams) if (sub.threadId == threadId) runCatching { sub.send(listOf(event)) }
        }
      }
    }
  }

  /**
   * One assistant reply streamed into [threadId] as [tokenChars]-char text deltas to subscribers that
   * accept them, and as whole-message updates to those that do not. Nothing leaves until [start].
   */
  inner class StreamedReply(private val threadId: String, private val text: String, private val tokenChars: Int = 11) {
    private var runId = ""
    private var messageId = ""
    private var itemId = ""
    private var offset = 0
    private var ordinal = 0L
    private var startedAt = ""

    val tokens: Int
      get() = (text.length + tokenChars - 1) / tokenChars

    val remaining: Int
      get() = (text.length - offset + tokenChars - 1) / tokenChars

    fun start() {
      synchronized(this@SeededT3Server) {
        val t = threadData[threadId] ?: error("unknown thread $threadId")
        val index = t.runs.size + 1
        runId = "$threadId-run-$index"
        messageId = "$threadId-am-$index"
        itemId = "$threadId-ai-$index"
        ordinal = (t.turnItems.lastOrNull()?.long("ordinal") ?: 0L) + 1L
        startedAt = isoAt(1_765_800_000_000L + (++appSequence) * 1000L)
        val userMessageId = "$threadId-um-$index"
        val prompt = "Explain the streaming path for turn $index."
        val run = makeRun(runId, t.id, index.toLong(), "running", startedAt, userMessageId)
        t.runs.add(run)
        log(t, "run.created", startedAt, run)
        val userMessage = makeMessage(userMessageId, t.id, runId, "user", prompt, false, startedAt)
        t.messages.add(userMessage)
        log(t, "message.updated", startedAt, userMessage)
        val userItem = makeUserItem("$threadId-ui-$index", t.id, runId, userMessageId, prompt, ordinal++, startedAt)
        t.turnItems.add(userItem)
        log(t, "turn-item.updated", startedAt, userItem)
        val message = makeMessage(messageId, t.id, runId, "assistant", "", true, startedAt)
        t.messages.add(message)
        log(t, "message.updated", startedAt, message)
        val item = makeAssistantItem(itemId, t.id, runId, messageId, "", ordinal, startedAt, streaming = true)
        t.turnItems.add(item)
        log(t, "turn-item.updated", startedAt, item)
        push(t, t.eventLog.takeLast(5).map { it.second }, emptyList())
      }
    }

    /** Sends the next token, and the completed reply after the last one. False once nothing is left. */
    fun emitNext(): Boolean {
      synchronized(this@SeededT3Server) {
        if (offset >= text.length) return false
        val t = threadData.getValue(threadId)
        val end = minOf(text.length, offset + tokenChars)
        val chunk = text.substring(offset, end)
        val sequence = ++appSequence
        t.sequence = sequence
        val delta =
          JsonObject(
            linkedMapOf(
              "kind" to JsonPrimitive("text-delta"),
              "sequence" to JsonPrimitive(sequence),
              "target" to JsonPrimitive("message"),
              "id" to JsonPrimitive(messageId),
              "mirrorItemId" to JsonPrimitive(itemId),
              "offset" to JsonPrimitive(offset),
              "chunk" to JsonPrimitive(chunk),
              "occurredAt" to JsonPrimitive(startedAt),
            ) + if (end == text.length) mapOf("done" to JsonPrimitive(true)) else emptyMap()
          )
        offset = end
        val current = makeMessage(messageId, t.id, runId, "assistant", text.substring(0, end), true, startedAt)
        t.messages.replaceAll { if (it.string("id") == messageId) current else it }
        val item = makeAssistantItem(itemId, t.id, runId, messageId, text.substring(0, end), ordinal, startedAt, streaming = true)
        t.turnItems.replaceAll { if (it.string("id") == itemId) item else it }
        val whole = wrapEvent(sequence, "message.updated", t.id, startedAt, current)
        push(t, listOf(whole), listOf(delta))
        if (offset >= text.length) complete(t)
        return true
      }
    }

    fun emitAll() {
      while (emitNext()) Unit
    }

    private fun complete(t: SeededThread) {
      val done = isoAt(1_765_800_000_000L + (++appSequence) * 1000L)
      t.sequence = appSequence
      val message = makeMessage(messageId, t.id, runId, "assistant", text, false, startedAt)
      t.messages.replaceAll { if (it.string("id") == messageId) message else it }
      log(t, "message.updated", done, message)
      val item = makeAssistantItem(itemId, t.id, runId, messageId, text, ordinal, startedAt)
      t.turnItems.replaceAll { if (it.string("id") == itemId) item else it }
      log(t, "turn-item.updated", done, item)
      val run = makeRun(runId, t.id, t.runs.size.toLong(), "completed", startedAt, "$threadId-um-${t.runs.size}", completedAt = done)
      t.runs.replaceAll { if (it.string("id") == runId) run else it }
      log(t, "run.updated", done, run)
      t.updatedAt = done
      push(t, t.eventLog.takeLast(3).map { it.second }, t.eventLog.takeLast(3).map { it.second })
    }

    private fun log(t: SeededThread, type: String, at: String, payload: JsonObject) {
      val sequence = ++appSequence
      t.sequence = sequence
      t.eventLog.add(sequence to wrapEvent(sequence, type, t.id, at, payload))
    }

    private fun push(t: SeededThread, whole: List<JsonElement>, deltas: List<JsonElement>) {
      for (sub in activeThreadStreams) {
        if (sub.threadId != t.id) continue
        val values = if (sub.textDeltas && deltas.isNotEmpty()) deltas else whole
        runCatching { sub.send(values) }
      }
    }
  }

  private fun seedHeavyDataset() {
    val baseMs = 1_765_700_000_000L
    for (p in 1..6) {
      val pid = "proj-$p"
      val ts = isoAt(baseMs + p * 1000L)
      projects[pid] =
        JsonObject(
          mapOf(
            "id" to JsonPrimitive(pid),
            "title" to JsonPrimitive("Workspace-$p"),
            "hasCustomTitle" to JsonPrimitive(false),
            "workspaceRoot" to JsonPrimitive("/Users/bench/Developer/Projects/repo-$p"),
            "repositoryIdentity" to JsonObject(mapOf("owner" to JsonPrimitive("bench-owner"), "name" to JsonPrimitive("repo-$p"))),
            "defaultModelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5.4"))),
            "defaultThreadEnvMode" to JsonPrimitive("worktree"),
            "autoPull" to JsonPrimitive(false),
            "faviconPath" to JsonNull,
            "projectIcon" to JsonNull,
            "scripts" to JsonArray(emptyList()),
            "trackedFolders" to JsonArray(emptyList()),
            "pinnedAt" to JsonNull,
            "archivedAt" to JsonNull,
            "createdAt" to JsonPrimitive(ts),
            "updatedAt" to JsonPrimitive(ts),
          )
        )
    }

    val namedSpecs =
      listOf(
        Triple("t-approval", "Fix production migration script", true),
        Triple("t-heavy-turn", "Deep refactor of sync engine", false),
        Triple("t-long-3000", "Long architecture thread", false),
        Triple("t-stale-small", "Small incremental update thread", false),
        Triple("t-stale-large", "Large burst update thread", false),
        Triple("t-untouched", "Old untouched cached thread", false),
        Triple("t-short-tools", "Quick CLI check", false),
      )
    for ((idx, spec) in namedSpecs.withIndex()) {
      val (tid, title, hasApproval) = spec
      val pid = "proj-${(idx % 6) + 1}"
      val ts = isoAt(baseMs + 500_000L - idx * 60_000L)
      activeThreads[tid] =
        makeShellThread(
          id = tid,
          projectId = pid,
          title = title,
          createdAt = ts,
          updatedAt = ts,
          pinned = idx == 0,
          settledAt = null,
          archivedAt = null,
          isSubagent = false,
          parentId = null,
          pendingApproval = hasApproval,
          unread = idx <= 2,
          itemCount = if (tid == "t-long-3000") 3600 else if (tid == "t-heavy-turn") 450 else 40,
        )
    }

    for (i in 1..28) {
      val tid = "active-$i"
      val ts = isoAt(baseMs + 400_000L - i * 30_000L)
      activeThreads[tid] =
        makeShellThread(
          id = tid,
          projectId = "proj-${(i % 6) + 1}",
          title = "Active task #$i implementing feature module",
          createdAt = ts,
          updatedAt = ts,
          pinned = i == 1,
          settledAt = null,
          archivedAt = null,
          isSubagent = false,
          parentId = null,
          pendingApproval = false,
          unread = i <= 3,
          itemCount = 24,
        )
    }

    for (i in 1..180) {
      val tid = "settled-$i"
      val ts = isoAt(baseMs - i * 3_600_000L)
      activeThreads[tid] =
        makeShellThread(
          id = tid,
          projectId = "proj-${(i % 6) + 1}",
          title = "Settled issue #$i completed review and merged",
          createdAt = ts,
          updatedAt = ts,
          pinned = false,
          settledAt = ts,
          archivedAt = null,
          isSubagent = false,
          parentId = null,
          pendingApproval = false,
          unread = false,
          itemCount = 30,
        )
    }

    for (i in 1..80) {
      val tid = "sub-$i"
      val ts = isoAt(baseMs - i * 120_000L)
      activeThreads[tid] =
        makeShellThread(
          id = tid,
          projectId = "proj-${(i % 6) + 1}",
          title = "Subagent worker #$i analyzing files",
          createdAt = ts,
          updatedAt = ts,
          pinned = false,
          settledAt = ts,
          archivedAt = null,
          isSubagent = true,
          parentId = "t-heavy-turn",
          pendingApproval = false,
          unread = false,
          itemCount = 18,
        )
    }

    for (i in 1..60) {
      val tid = "arch-$i"
      val ts = isoAt(baseMs - 10_000_000_000L - i * 3_600_000L)
      archivedThreads[tid] =
        makeShellThread(
          id = tid,
          projectId = "proj-${(i % 6) + 1}",
          title = "Archived thread #$i",
          createdAt = ts,
          updatedAt = ts,
          pinned = false,
          settledAt = ts,
          archivedAt = ts,
          isSubagent = false,
          parentId = null,
          pendingApproval = false,
          unread = false,
          itemCount = 12,
        )
    }

    threadData["t-short-tools"] = buildSeededThread("t-short-tools", "proj-1", "Quick CLI check", turns = 5, toolsPerTurn = 3, reasoningPerTurn = 1, reasoningBytes = 1500, subagentsPerTurn = 0, lastTurnHeavy = false)
    threadData["t-heavy-turn"] = buildSeededThread("t-heavy-turn", "proj-2", "Deep refactor of sync engine", turns = 10, toolsPerTurn = 28, reasoningPerTurn = 4, reasoningBytes = 1500, subagentsPerTurn = 1, lastTurnHeavy = true)
    threadData["t-long-3000"] = buildSeededThread("t-long-3000", "proj-3", "Long architecture thread", turns = 120, toolsPerTurn = 4, reasoningPerTurn = 1, reasoningBytes = 600, subagentsPerTurn = 0, lastTurnHeavy = false)
    threadData["t-stale-small"] = buildSeededThread("t-stale-small", "proj-4", "Small incremental update thread", turns = 12, toolsPerTurn = 3, reasoningPerTurn = 1, reasoningBytes = 900, subagentsPerTurn = 0, lastTurnHeavy = false)
    threadData["t-stale-large"] = buildSeededThread("t-stale-large", "proj-5", "Large burst update thread", turns = 12, toolsPerTurn = 5, reasoningPerTurn = 2, reasoningBytes = 1200, subagentsPerTurn = 1, lastTurnHeavy = false)
    threadData["t-untouched"] = buildSeededThread("t-untouched", "proj-6", "Old untouched cached thread", turns = 15, toolsPerTurn = 12, reasoningPerTurn = 2, reasoningBytes = 1200, subagentsPerTurn = 1, lastTurnHeavy = false)
    threadData["t-approval"] = buildSeededThread("t-approval", "proj-1", "Fix production migration script", turns = 6, toolsPerTurn = 5, reasoningPerTurn = 1, reasoningBytes = 1000, subagentsPerTurn = 0, lastTurnHeavy = false, withPendingApproval = true)
    for (i in 1..28) {
      val tid = "active-$i"
      val turns = if (i <= 10) 5 else 2
      threadData[tid] = buildSeededThread(tid, "proj-${(i % 6) + 1}", "Active task #$i implementing feature module", turns = turns, toolsPerTurn = 4, reasoningPerTurn = 1, reasoningBytes = 800, subagentsPerTurn = 0, lastTurnHeavy = false)
    }
  }

  private fun variedText(seed: Int, targetChars: Int): String {
    val words =
      arrayOf(
        "projection", "cursor", "snapshot", "sequence", "sqlite", "transaction", "websocket", "deflate",
        "coroutine", "dispatcher", "reducer", "checkpoint", "subagent", "markdown", "segment", "ledger",
        "reconcile", "outbox", "session", "protocol", "latency", "throughput", "payload", "compaction",
        "deferred", "anchor", "ordinal", "watermark", "eviction", "liveness", "heartbeat", "handshake",
        "serializer", "allocation", "buffer", "viewport", "scroll", "composer", "approval", "request",
        "lineage", "settled", "archived", "boundary", "invariant", "manifest", "digest", "fallback",
      )
    val sb = StringBuilder(targetChars + 64)
    var x = (seed * 2654435761L) xor 0x1E3779B97F4A7C15L
    var step = 0
    while (sb.length < targetChars) {
      x = x xor (x shl 13)
      x = x xor (x ushr 7)
      x = x xor (x shl 17)
      val w = words[((x ushr 1) % words.size).toInt()]
      sb.append(w)
      if (step % 7 == 6) sb.append('_').append((x and 0xFFF).toString(16)).append(". ")
      else sb.append(' ')
      step++
    }
    return sb.toString()
  }

  private fun buildSeededThread(
    id: String,
    projectId: String,
    title: String,
    turns: Int,
    toolsPerTurn: Int,
    reasoningPerTurn: Int,
    reasoningBytes: Int,
    subagentsPerTurn: Int,
    lastTurnHeavy: Boolean,
    withPendingApproval: Boolean = false,
  ): SeededThread {
    val runs = ArrayList<JsonObject>()
    val messages = ArrayList<JsonObject>()
    val subagents = ArrayList<JsonObject>()
    val requests = ArrayList<JsonObject>()
    val items = ArrayList<JsonObject>()
    var ord = 1L
    var ts = "2026-12-15T08:00:00.000Z"
    val baseMs = 1_765_780_000_000L

    for (t in 0 until turns) {
      val runId = "$id-run-${t + 1}"
      val isLast = t == turns - 1
      ts = isoAt(baseMs + t * 60_000L)
      val runStatus = if (isLast && withPendingApproval) "waiting" else "completed"
      runs.add(makeRun(runId, id, (t + 1).toLong(), runStatus, ts, "$id-um-${t + 1}"))

      val uMsgId = "$id-um-${t + 1}"
      val uText = "Turn ${t + 1}: inspect the sync pipeline for $id and verify invariants across modules."
      messages.add(makeMessage(uMsgId, id, runId, "user", uText, false, ts))
      items.add(makeUserItem("$id-ui-${t + 1}", id, runId, uMsgId, uText, ord++, ts))

      val nTools = if (isLast && lastTurnHeavy) 90 else toolsPerTurn
      val nReason = if (isLast && lastTurnHeavy) 12 else reasoningPerTurn
      val nSub = if (isLast && lastTurnHeavy) 2 else subagentsPerTurn

      for (r in 0 until nReason) {
        val reasonText = "**Analyzing step $t-$r (${id.hashCode() + t * 31 + r})**\n" + variedText(id.hashCode() + t * 1009 + r * 37, reasoningBytes)
        items.add(makeReasoningItem("$id-rs-$t-$r", id, runId, reasonText, ord++, ts))
      }
      for (k in 0 until nTools) {
        val cmd = "rg -n 'sym_${t}_${k}_${((t * 97 + k * 53) and 0xFFF).toString(16)}' apps/android-native/core/src/commonMain/kotlin/dev/deepu/fast/core/sync/Module_${k % 17}.kt"
        items.add(makeCommandItem("$id-cmd-$t-$k", id, runId, cmd, ord++, ts))
      }
      for (s in 0 until nSub) {
        val subId = "$id-sub-$t-$s"
        val prompt = "Inspect subagent target $t/$s: " + variedText(id.hashCode() + t * 5003 + s * 97 + 1, 2200)
        val result = "Report for subagent $t/$s: " + variedText(id.hashCode() + t * 5003 + s * 97 + 2, 2600)
        subagents.add(makeSubagentRecord(subId, id, runId, "Researcher $s", prompt, result, ts))
        items.add(makeSubagentItem("$id-subitem-$t-$s", id, runId, subId, "Researcher $s", prompt, result, ord++, ts))
      }

      if (isLast && withPendingApproval) {
        val reqId = "$id-req-pending"
        requests.add(makeApprovalRequest(reqId, id, runId, ts))
        items.add(makeApprovalItem("$id-reqitem-pending", id, runId, reqId, ord++, ts))
      } else {
        val aMsgId = "$id-am-${t + 1}"
        val aText =
          if (isLast && lastTurnHeavy) {
            "## Sync Audit Summary for $id (turn ${t + 1})\n\n" + variedText(id.hashCode() + t * 7919, 3200)
          } else {
            "Completed turn ${t + 1} for $id: " + variedText(id.hashCode() + t * 4099, 280)
          }
        messages.add(makeMessage(aMsgId, id, runId, "assistant", aText, false, ts))
        items.add(makeAssistantItem("$id-ai-${t + 1}", id, runId, aMsgId, aText, ord++, ts))
      }
    }
    return SeededThread(id, projectId, title, appSequence, runs, messages, subagents, requests, items, ArrayList(), ts)
  }

  private fun handleConnection(sock: Socket) {
    val input = BufferedInputStream(sock.getInputStream())
    val output = sock.getOutputStream()
    while (running.get() && !sock.isClosed) {
      val requestLine = readLine(input) ?: return
      if (requestLine.isEmpty()) continue
      val parts = requestLine.split(" ")
      if (parts.size < 2) return
      val method = parts[0]
      val target = parts[1]
      val headers = LinkedHashMap<String, String>()
      while (true) {
        val line = readLine(input) ?: return
        if (line.isEmpty()) break
        val sep = line.indexOf(':')
        if (sep > 0) headers[line.substring(0, sep).trim().lowercase()] = line.substring(sep + 1).trim()
      }
      val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
      val bodyBytes =
        if (contentLength > 0) {
          val buf = ByteArray(contentLength)
          var off = 0
          while (off < contentLength) {
            val r = input.read(buf, off, contentLength - off)
            if (r <= 0) return
            off += r
          }
          buf
        } else ByteArray(0)

      if (headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
        handleWebSocket(sock, input, output, target, headers)
        return
      }
      httpRequests.incrementAndGet()
      handleHttp(output, method, target, headers, bodyBytes)
      if (headers["connection"]?.equals("close", ignoreCase = true) == true) return
    }
  }

  private fun handleHttp(output: OutputStream, method: String, target: String, headers: Map<String, String>, body: ByteArray) {
    val qIdx = target.indexOf('?')
    val path = if (qIdx >= 0) target.substring(0, qIdx) else target
    val query = parseQuery(if (qIdx >= 0) target.substring(qIdx + 1) else "")
    val acceptGzip = headers["accept-encoding"]?.contains("gzip", ignoreCase = true) == true

    when {
      method == "GET" && path == "/.well-known/t3/environment" -> {
        val json =
          """{"environmentId":"$environmentId","label":"Bench Host","serverVersion":"0.1.17","orchestrationProtocolVersion":2,"capabilities":{"accessTokenRenewal":true,"shellThreadFamilies":true,"shellOlderSettled":true,"socketAckWindow":4}}"""
        writeHttpResponse(output, 200, json, acceptGzip)
      }
      method == "POST" && path == "/oauth/token" -> {
        val json = """{"access_token":"BENCH_TOKEN","token_type":"DPoP","expires_in":3600,"scope":"orchestration:read orchestration:write"}"""
        writeHttpResponse(output, 200, json, acceptGzip)
      }
      method == "GET" && path.startsWith("/api/orchestration/threads/") && path.endsWith("/history") -> {
        val threadId = URLDecoder.decode(path.removePrefix("/api/orchestration/threads/").removeSuffix("/history"), "UTF-8")
        val pageJson = buildHistoryPage(threadId, query)
        if (pageJson == null) writeHttpResponse(output, 404, """{"error":"not_found"}""", false)
        else writeHttpResponse(output, 200, pageJson.toString(), acceptGzip)
      }
      else -> writeHttpResponse(output, 404, """{"error":"not_found"}""", false)
    }
  }

  private fun writeHttpResponse(output: OutputStream, code: Int, bodyText: String, gzip: Boolean) {
    val raw = bodyText.toByteArray(Charsets.UTF_8)
    rawDecodedHttpTxBytes.addAndGet(raw.size.toLong())
    val payload =
      if (gzip && raw.size > 256) {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(raw) }
        bos.toByteArray()
      } else raw
    val encodingHeader = if (payload !== raw) "Content-Encoding: gzip\r\n" else ""
    val head =
      "HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\n" +
        "Content-Type: application/json\r\n" +
        encodingHeader +
        "Content-Length: ${payload.size}\r\n" +
        "Connection: keep-alive\r\n\r\n"
    output.write(head.toByteArray(Charsets.US_ASCII))
    output.write(payload)
    output.flush()
  }

  private fun handleWebSocket(sock: Socket, input: BufferedInputStream, output: OutputStream, target: String, headers: Map<String, String>) {
    wsUpgrades.incrementAndGet()
    val key = headers["sec-websocket-key"] ?: return
    val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
    val wantDeflate = headers["sec-websocket-extensions"]?.contains("permessage-deflate", ignoreCase = true) == true
    if (wantDeflate) deflateNegotiatedCount.incrementAndGet()

    val resp =
      buildString {
        append("HTTP/1.1 101 Switching Protocols\r\n")
        append("Upgrade: websocket\r\n")
        append("Connection: Upgrade\r\n")
        append("Sec-WebSocket-Accept: $accept\r\n")
        if (wantDeflate) append("Sec-WebSocket-Extensions: permessage-deflate\r\n")
        append("\r\n")
      }
    output.write(resp.toByteArray(Charsets.US_ASCII))
    output.flush()

    val socketId = socketIds.incrementAndGet()
    val asked = parseQuery(target.substringAfter('?', ""))
    socketWindows[socketId] = asked["ackWindow"]?.toIntOrNull() ?: 1
    val partChars = if (asked["frameParts"] == "1") FRAME_PART_CHARS else Int.MAX_VALUE
    windowsSinceReset.add(socketWindows.getValue(socketId))
    val writeLock = Any()
    val deflater = if (wantDeflate) Deflater(Deflater.DEFAULT_COMPRESSION, true) else null
    val inflater = if (wantDeflate) Inflater(true) else null

    fun sendMessage(text: String): Long {
      val raw = text.toByteArray(Charsets.UTF_8)
      rawDecodedWsTxBytes.addAndGet(raw.size.toLong())
      synchronized(writeLock) {
        val compress = deflater != null && raw.size >= 128
        val payload =
          if (compress) {
            deflateMessage(deflater!!, raw)
          } else raw
        compressedWsTxBytes.addAndGet(payload.size.toLong())
        writeWsFrame(output, opcode = 0x1, rsv1 = compress, payload = payload)
        return frameBytes(payload.size, masked = false)
      }
    }

    fun sendWsText(text: String): Long =
      synchronized(writeLock) {
        val parts = text.chunked(partChars)
        parts.withIndex().sumOf { (index, part) -> sendMessage(if (index < parts.lastIndex) "\u001e$part" else part) }
      }

    fun chunkFrame(requestId: String, values: List<JsonElement>): String =
      JsonObject(
        mapOf(
          "_tag" to JsonPrimitive("Chunk"),
          "requestId" to JsonPrimitive(requestId),
          "values" to JsonArray(values),
        )
      ).toString()

    fun sendChunk(requestId: String, values: List<JsonElement>) {
      chunkFrames.incrementAndGet()
      streamChunks.computeIfAbsent("$socketId/$requestId") { AtomicLong(0) }.incrementAndGet()
      sendWsText(chunkFrame(requestId, values))
    }

    fun exitFrame(requestId: String, value: JsonElement): String =
      JsonObject(
        mapOf(
          "_tag" to JsonPrimitive("Exit"),
          "requestId" to JsonPrimitive(requestId),
          "exit" to JsonObject(mapOf("_tag" to JsonPrimitive("Success"), "value" to value)),
        )
      ).toString()

    fun sendExitSuccess(requestId: String, value: JsonElement): Long = sendWsText(exitFrame(requestId, value))

    val connStreams = ArrayList<ActiveThreadStream>()
    val din = DataInputStream(input)
    try {
      while (running.get() && !sock.isClosed) {
        val b0 = din.read()
        if (b0 < 0) break
        val b1 = din.read()
        if (b1 < 0) break
        val rsv1 = (b0 and 0x40) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = din.readUnsignedShort().toLong()
        else if (len == 127L) len = din.readLong()
        val mask = if (masked) ByteArray(4).also { din.readFully(it) } else null
        val payload = ByteArray(len.toInt())
        din.readFully(payload)
        if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()

        framesInHand.incrementAndGet()
        try {
          when (opcode) {
            0x8 -> {
              synchronized(writeLock) { writeWsFrame(output, 0x8, false, ByteArray(0)) }
              break
            }
            0x9 -> synchronized(writeLock) { writeWsFrame(output, 0xA, false, payload) }
            0x1 -> {
              val decodedBytes = if (rsv1 && inflater != null) inflateMessage(inflater, payload) else payload
              val text = decodedBytes.decodeToString()
              val elem = WireJson.parseToJsonElement(text)
              val frames = if (elem is JsonArray) elem.map { it as JsonObject } else listOf(elem as JsonObject)
              for (frame in frames) {
                when (frame.string("_tag")) {
                  "Ping" -> {
                    pingFrames.incrementAndGet()
                    sendWsText("""{"_tag":"Pong"}""")
                  }
                  "Ack" -> {
                    ackFrames.incrementAndGet()
                    frame.string("requestId")?.let { streamAcks.computeIfAbsent("$socketId/$it") { AtomicLong(0) }.incrementAndGet() }
                  }
                  "Interrupt" -> {
                    interruptFrames.incrementAndGet()
                    val targetId = frame.string("requestId")
                    if (targetId != null) {
                      interruptedStreams.add("$socketId/$targetId")
                      val removed = connStreams.filter { it.requestId == targetId }
                      connStreams.removeAll(removed)
                      activeThreadStreams.removeAll(removed)
                    }
                  }
                  "Request" -> {
                    val reqId = frame.string("id") ?: continue
                    val tag = frame.string("tag") ?: continue
                    streamTags["$socketId/$reqId"] = tag
                    val reqPayload = frame.obj("payload") ?: JsonObject(emptyMap())
                    when (tag) {
                      "server.getConfig" -> {
                        configRpcs.incrementAndGet()
                        check(frames.size == 1) { "a config request shared its message with ${frames.size - 1} other frames, so its bytes cannot be attributed" }
                        configTxBytes.addAndGet(frameBytes(payload.size, masked))
                        val reply = exitFrame(reqId, customConfig?.invoke(reqPayload) ?: serverConfig())
                        configDecodedBytes.addAndGet(reply.toByteArray(Charsets.UTF_8).size.toLong())
                        configRxBytes.addAndGet(sendWsText(reply))
                      }
                      "subscribeServerConfig" -> {
                        configRpcs.incrementAndGet()
                        check(frames.size == 1) { "a config request shared its message with ${frames.size - 1} other frames, so its bytes cannot be attributed" }
                        configTxBytes.addAndGet(frameBytes(payload.size, masked))
                        val event =
                          customConfigStream?.invoke(reqPayload) ?: run {
                            val cfg = serverConfig()
                            val known = reqPayload.string("knownConfigDigest")
                            val digest = ConfigDigest.ofConfigJson(cfg.toString())
                            if (known != null && known == digest) {
                              JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshotUnchanged")))
                            } else {
                              JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to cfg))
                            }
                          }
                        val reply = chunkFrame(reqId, listOf(event))
                        streamChunks.computeIfAbsent("$socketId/$reqId") { AtomicLong(0) }.incrementAndGet()
                        configDecodedBytes.addAndGet(reply.toByteArray(Charsets.UTF_8).size.toLong())
                        configRxBytes.addAndGet(sendWsText(reply))
                      }
                      "orchestration.subscribeShell" -> {
                        subscribeShellCalls.incrementAndGet()
                        val chunks = handleSubscribeShell(reqPayload)
                        val values = chunks.flatten()
                        subscribes.add(SubscribeRecord("shell", reqPayload.toString(), flagsOf(reqPayload), snapshotForm(values), null, isMarkerOnly(values)))
                        for (chunk in chunks) sendChunk(reqId, chunk)
                      }
                      "orchestration.subscribeThread" -> {
                        subscribeThreadCalls.incrementAndGet()
                        val tid = reqPayload.string("threadId")
                        val values = handleSubscribeThread(reqPayload)
                        subscribes.add(SubscribeRecord("thread", reqPayload.toString(), flagsOf(reqPayload), snapshotForm(values), tid, isMarkerOnly(values)))
                        sendChunk(reqId, values)
                        if (tid != null) {
                          val sub = ActiveThreadStream(tid, reqId, reqPayload.bool("acceptTextDeltas") == true) { evs -> sendChunk(reqId, evs) }
                          connStreams.add(sub)
                          activeThreadStreams.add(sub)
                        }
                      }
                      "orchestration.dispatchCommand" -> {
                        if (reqPayload.string("type") == "thread.visit") {
                          visitCommands.incrementAndGet()
                          recordVisit(reqPayload)
                        } else {
                          dispatchCommandCalls.incrementAndGet()
                        }
                        sendExitSuccess(reqId, JsonObject(mapOf("sequence" to JsonPrimitive(appSequence))))
                      }
                      "orchestration.getOlderSettledThreads" -> {
                        getOlderSettledCalls.incrementAndGet()
                        sendExitSuccess(reqId, handleOlderSettled(reqPayload))
                      }
                      "orchestration.getTurnItem" -> {
                        getTurnItemCalls.incrementAndGet()
                        sendExitSuccess(reqId, handleGetTurnItem(reqPayload))
                      }
                    }
                  }
                }
              }
            }
          }
        } finally {
          lastFrameAtNs = System.nanoTime()
          framesInHand.decrementAndGet()
        }
      }
    } finally {
      closedSockets.add(socketId)
      activeThreadStreams.removeAll(connStreams)
      deflater?.end()
      inflater?.end()
    }
  }

  internal fun handleSubscribeShell(input: JsonObject): List<List<JsonElement>> {
    val afterSeq = input.long("afterSequence")
    val omitIdleSubagents = input.bool("omitIdleSubagents") == true
    val omitOlderSettled = input.bool("omitOlderSettled") == true
    val compactShell = input.bool("compactShell") == true
    val compactIds = input.bool("compactIds") == true
    val wantMarker = input.bool("requestCompletionMarker") == true

    val snapshot: List<List<JsonElement>> =
      synchronized(this) {
        val currentSeq = appSequence
        if (afterSeq != null && afterSeq == currentSeq) {
          if (simulateHostLatency) preciseSleepMs(4)
          val vals = ArrayList<JsonElement>()
          if (wantMarker) vals.add(JsonObject(mapOf("kind" to JsonPrimitive("synchronized"), "throughSequence" to JsonPrimitive(currentSeq))))
          return listOf(vals)
        }
        if (afterSeq != null && afterSeq < currentSeq && afterSeq >= changeLogMinSequence - 1 && (currentSeq - afterSeq) <= 512) {
          if (simulateHostLatency) preciseSleepMs(5)
          val touched = LinkedHashMap<String, Long>()
          for ((seq, tid) in shellChangeLog) if (seq > afterSeq) touched[tid] = seq
          val vals = ArrayList<JsonElement>()
          for ((tid, seq) in touched.entries.sortedBy { it.value }) {
            val row = activeThreads[tid] ?: continue
            val item =
              JsonObject(
                mapOf(
                  "kind" to JsonPrimitive("thread.updated"),
                  "sequence" to JsonPrimitive(seq),
                  "location" to JsonPrimitive("active"),
                  "thread" to if (compactShell) compactThreadShell(row) else row,
                ) + if (compactShell) mapOf("compactShell" to JsonPrimitive(true)) else emptyMap()
              )
            vals.add(item)
          }
          if (wantMarker) vals.add(JsonObject(mapOf("kind" to JsonPrimitive("synchronized"), "throughSequence" to JsonPrimitive(currentSeq))))
          return listOf(vals)
        }
        if (simulateHostLatency) {
          val trimmed = omitIdleSubagents && omitOlderSettled
          preciseSleepMs(if (trimmed) 12 else 350)
        }
        val selectedActive = ArrayList<JsonObject>()
        val settledAll = ArrayList<JsonObject>()
        for (thread in activeThreads.values) {
          val isSub = thread.obj("lineage")?.string("relationshipToParent") == "subagent"
          if (omitIdleSubagents && isSub && thread.string("status") == "idle") continue
          if (thread["settledAt"] != null && thread["settledAt"] != JsonNull) settledAll.add(thread)
          else selectedActive.add(thread)
        }
        settledAll.sortWith(compareByDescending<JsonObject> { it.string("settledAt") ?: "" }.thenBy { it.string("id") ?: "" })
        val keptSettled = if (omitOlderSettled) settledAll.take(25) else settledAll
        val omittedSettled = if (omitOlderSettled && settledAll.size > 25) settledAll.drop(25) else emptyList()
        selectedActive.addAll(keptSettled)

        val projList = projects.values.map { if (compactShell) compactProjectShell(it) else it }
        val threadList = selectedActive.map { if (compactShell) compactThreadShell(it) else it }
        val olderCounts =
          omittedSettled.groupingBy { it.string("projectId")!! }.eachCount().entries.map { (pid, c) ->
            JsonObject(mapOf("projectId" to JsonPrimitive(pid), "count" to JsonPrimitive(c)))
          }
        val snapMap =
          linkedMapOf<String, JsonElement>(
            "snapshotSequence" to JsonPrimitive(currentSeq),
            "projects" to JsonArray(projList),
            "threads" to JsonArray(threadList),
          )
        if (!compactShell) snapMap["archivedThreads"] = JsonArray(emptyList())
        if (omitOlderSettled && omittedSettled.isNotEmpty()) {
          val beforeIso = keptSettled.lastOrNull()?.string("settledAt") ?: "2026-12-10T00:00:00.000Z"
          snapMap["olderSettled"] =
            JsonObject(
              mapOf(
                "before" to JsonPrimitive(beforeIso),
                "asOfSequence" to JsonPrimitive(currentSeq),
                "counts" to JsonArray(olderCounts),
              )
            )
        }
        var snapContainer = JsonObject(snapMap)
        var ids: List<String>? = null
        if (compactIds) {
          val (interned, table) = internShellStrings(snapContainer)
          snapContainer = interned
          if (table.isNotEmpty()) ids = table
        }
        val snapItemMap =
          linkedMapOf<String, JsonElement>(
            "kind" to JsonPrimitive("snapshot"),
            "snapshot" to snapContainer,
          )
        if (compactShell) snapItemMap["compactShell"] = JsonPrimitive(true)
        if (ids != null) snapItemMap["ids"] = JsonArray(ids.map(::JsonPrimitive))

        val out = ArrayList<List<JsonElement>>()
        out.add(listOf(JsonObject(snapItemMap)))
        if (wantMarker) out.add(listOf(JsonObject(mapOf("kind" to JsonPrimitive("synchronized")))))
        out
      }
    return snapshot
  }

  private fun handleOlderSettled(input: JsonObject): JsonObject {
    val compactShell = input.bool("compactShell") == true
    val compactIds = input.bool("compactIds") == true
    val before = input.obj("before")
    val beforeSettledAt = before?.string("settledAt")
    val beforeThreadId = before?.string("threadId")
    val projectFilter = (input["projectIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet()?.takeIf { it.isNotEmpty() }
    val limit = (input.long("limit")?.toInt() ?: 25).coerceIn(0, 100)
    val (seq, matching, allBefore) =
      synchronized(this) {
        val settled =
          activeThreads.values
            .filter {
              it.obj("lineage")?.string("relationshipToParent") != "subagent" &&
                it["settledAt"] != null &&
                it["settledAt"] != JsonNull &&
                (projectFilter == null || it.string("projectId") in projectFilter)
            }
            .sortedWith(compareByDescending<JsonObject> { it.string("settledAt") ?: "" }.thenBy { it.string("id") ?: "" })
        val olderThanCut =
          if (beforeSettledAt == null) settled
          else settled.filter { (it.string("settledAt") ?: "") < beforeSettledAt }
        val belowCursor =
          if (beforeSettledAt == null) settled
          else
            settled.filter { row ->
              val sa = row.string("settledAt") ?: ""
              val id = row.string("id") ?: ""
              sa < beforeSettledAt || (beforeThreadId != null && sa == beforeSettledAt && id > beforeThreadId)
            }
        Triple(appSequence, belowCursor.take(limit), olderThanCut)
      }
    val page = matching.map { if (compactShell) compactThreadShell(it) else it }
    val counts =
      if (limit > 0) emptyList()
      else allBefore.groupingBy { it.string("projectId")!! }.eachCount().entries.map { (pid, c) ->
        JsonObject(mapOf("projectId" to JsonPrimitive(pid), "count" to JsonPrimitive(c)))
      }
    var container =
      JsonObject(
        mapOf(
          "snapshotSequence" to JsonPrimitive(seq),
          "threads" to JsonArray(page),
          "counts" to JsonArray(counts),
        )
      )
    var ids: List<String>? = null
    if (compactIds) {
      val (interned, table) = internShellStrings(container)
      container = interned
      if (table.isNotEmpty()) ids = table
    }
    val map = linkedMapOf<String, JsonElement>()
    map.putAll(container)
    if (compactShell) map["compactShell"] = JsonPrimitive(true)
    if (ids != null) map["ids"] = JsonArray(ids.map(::JsonPrimitive))
    return JsonObject(map)
  }

  private fun handleGetTurnItem(input: JsonObject): JsonObject {
    val threadId = input.string("threadId") ?: return JsonObject(emptyMap())
    val itemId = input.string("itemId") ?: return JsonObject(emptyMap())
    val item = synchronized(this) { threadData[threadId]?.turnItems?.firstOrNull { it.string("id") == itemId } }
    return JsonObject(mapOf("item" to (item ?: JsonNull)))
  }

  internal fun handleSubscribeThread(input: JsonObject): List<JsonElement> {
    val threadId = input.string("threadId") ?: error("missing threadId")
    val afterSeq = input.long("afterSequence")
    val wantMarker = input.bool("requestCompletionMarker") == true
    val acceptBounded = input.bool("acceptBoundedSnapshot") == true
    val acceptPruned = input.bool("acceptPrunedOffWindowMessages") == true
    val acceptCompactTurnItems = input.bool("acceptCompactTurnItems") == true
    val acceptCompactIds = input.bool("acceptCompactIds") == true
    val acceptDeduped = input.bool("acceptDedupedBodies") == true
    val acceptCompactBodies = input.bool("acceptCompactItemBodies") == true
    val acceptDeferredWork = input.bool("acceptDeferredWork") == true
    val acceptDeferredTurns = input.bool("acceptDeferredTurns") == true

    synchronized(this) {
      val t = threadData[threadId] ?: error("unknown thread $threadId")
      if (afterSeq != null && afterSeq == t.sequence) {
        if (simulateHostLatency) preciseSleepMs(2)
        return if (wantMarker) listOf(JsonObject(mapOf("kind" to JsonPrimitive("synchronized")))) else emptyList()
      }
      if (afterSeq != null && afterSeq < t.sequence) {
        val missed = t.eventLog.filter { it.first > afterSeq }
        if (missed.isNotEmpty() && missed.size <= 128) {
          val rawBytes = missed.sumOf { it.second.toString().length }
          if (rawBytes <= 1_048_576) {
            if (simulateHostLatency) preciseSleepMs(3)
            val out = ArrayList<JsonElement>(missed.size + 1)
            for ((_, ev) in missed) out.add(ev)
            if (wantMarker) out.add(JsonObject(mapOf("kind" to JsonPrimitive("synchronized"))))
            return out
          }
        }
      }

      if (simulateHostLatency) {
        preciseSleepMs(threadSnapshotMs ?: if (acceptDeferredWork && acceptDeferredTurns) 22 else 110)
      }

      val allItems = t.turnItems
      val userIndices = allItems.indices.filter { allItems[it].string("type") == "user_message" }
      val startIndex =
        if (acceptBounded && userIndices.size > 10) {
          userIndices[userIndices.size - 10]
        } else 0
      val windowItems =
        if (acceptBounded && allItems.size - startIndex > 500) {
          allItems.subList(allItems.size - 500, allItems.size)
        } else {
          allItems.subList(startIndex, allItems.size)
        }
      val hasMoreHistory = startIndex > 0 || windowItems.size < allItems.size
      val historyCursor = if (hasMoreHistory) "cursor:${windowItems.first().long("ordinal")}" else null

      val projectedWindow =
        if (acceptDeferredWork) {
          deferCompletedWork(t, windowItems, acceptDeferredTurns)
        } else windowItems

      val compactedItems =
        if (acceptCompactBodies) projectedWindow.map(::compactTurnItemBody) else projectedWindow
      val compactedSubagents =
        if (acceptCompactBodies) t.subagents.map(::compactSubagentRecord) else t.subagents

      val windowMessageIds = compactedItems.mapNotNullTo(HashSet()) { it.string("messageId") }
      val selectedMessages =
        if (acceptPruned) t.messages.filter { it.string("id") in windowMessageIds } else t.messages

      val windowSubagentIds = compactedItems.mapNotNullTo(HashSet()) { it.string("subagentId") }
      val selectedSubagents = compactedSubagents.filter { it.string("id") in windowSubagentIds }

      val msgTextById = selectedMessages.associate { it.string("id")!! to (it.string("text") ?: "") }
      val subById = selectedSubagents.associateBy { it.string("id")!! }
      val finalItems =
        if (acceptDeduped) {
          compactedItems.map { dedupeItemBody(it, msgTextById, subById) }
        } else compactedItems

      val visibleRows =
        finalItems.mapIndexed { idx, item ->
          JsonObject(
            mapOf(
              "position" to JsonPrimitive(idx),
              "visibility" to JsonPrimitive("local"),
              "sourceThreadId" to JsonPrimitive(t.id),
              "sourceItemId" to JsonPrimitive(item.string("id")!!),
              "item" to item,
            )
          )
        }

      val turnItemsOut = if (acceptCompactTurnItems) emptyList<JsonObject>() else finalItems

      val row = activeThreads[t.id]
      val threadObj =
        JsonObject(
          mapOf(
            "id" to JsonPrimitive(t.id),
            "projectId" to JsonPrimitive(t.projectId),
            "title" to JsonPrimitive(t.title),
            "providerInstanceId" to JsonPrimitive("codex"),
            "modelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5.4"))),
            "runtimeMode" to JsonPrimitive("full-access"),
            "interactionMode" to JsonPrimitive("default"),
            "branch" to JsonPrimitive("main"),
            "worktreePath" to JsonNull,
            "activeProviderThreadId" to JsonNull,
            "lineage" to (row?.get("lineage") ?: JsonObject(mapOf("parentThreadId" to JsonNull, "relationshipToParent" to JsonNull, "rootThreadId" to JsonPrimitive(t.id)))),
            "createdAt" to JsonPrimitive("2026-12-15T08:00:00.000Z"),
            "updatedAt" to JsonPrimitive(t.updatedAt),
            "archivedAt" to JsonNull,
            "settledAt" to (row?.get("settledAt") ?: JsonNull),
            "settledOverride" to (row?.get("settledOverride") ?: JsonNull),
            "lastVisitedAt" to (t.lastVisitedAt?.let(::JsonPrimitive) ?: row?.get("lastVisitedAt") ?: JsonNull),
            "deletedAt" to JsonNull,
          )
        )

      var projObj =
        JsonObject(
          mapOf(
            "thread" to threadObj,
            "runs" to JsonArray(t.runs),
            "attempts" to JsonArray(emptyList()),
            "nodes" to JsonArray(emptyList()),
            "subagents" to JsonArray(selectedSubagents),
            "providerSessions" to JsonArray(emptyList()),
            "providerThreads" to JsonArray(emptyList()),
            "providerTurns" to JsonArray(emptyList()),
            "runtimeRequests" to JsonArray(t.runtimeRequests),
            "messages" to JsonArray(selectedMessages),
            "plans" to JsonArray(emptyList()),
            "turnItems" to JsonArray(turnItemsOut),
            "checkpointScopes" to JsonArray(emptyList()),
            "checkpoints" to JsonArray(emptyList()),
            "contextHandoffs" to JsonArray(emptyList()),
            "contextTransfers" to JsonArray(emptyList()),
            "visibleTurnItems" to JsonArray(visibleRows),
            "updatedAt" to JsonPrimitive(t.updatedAt),
          )
        )

      var idTable: List<JsonElement>? = null
      if (acceptCompactIds) {
        val (interned, table) = internRecordIds(projObj)
        projObj = interned
        idTable = table
      }

      val snapMap =
        linkedMapOf<String, JsonElement>(
          "kind" to JsonPrimitive("snapshot"),
          "snapshotSequence" to JsonPrimitive(t.sequence),
          "projection" to projObj,
          "historyCursor" to (historyCursor?.let(::JsonPrimitive) ?: JsonNull),
          "hasMoreHistory" to JsonPrimitive(hasMoreHistory),
          "latestLocalTurnOrdinal" to JsonPrimitive(allItems.lastOrNull()?.long("ordinal") ?: 0L),
        )
      if (acceptCompactTurnItems && finalItems.isNotEmpty()) snapMap["turnItemsOmitLocalVisible"] = JsonPrimitive(true)
      if (idTable != null) snapMap["ids"] = JsonArray(idTable)

      val out = ArrayList<JsonElement>(2)
      out.add(JsonObject(snapMap))
      if (wantMarker) out.add(JsonObject(mapOf("kind" to JsonPrimitive("synchronized"))))
      return out
    }
  }

  private fun deferCompletedWork(t: SeededThread, window: List<JsonObject>, deferTurns: Boolean): List<JsonObject> {
    val completedRuns = t.runs.filter { it.string("status") == "completed" }.mapNotNullTo(HashSet()) { it.string("id") }
    val byRun = window.groupBy { it.string("runId") }
    val out = ArrayList<JsonObject>(window.size)
    val deferredRunHandled = HashSet<String>()
    for (item in window) {
      val runId = item.string("runId")
      if (runId == null || runId !in completedRuns) {
        out.add(item)
        continue
      }
      val type = item.string("type")
      if (type == "user_message" || type == "assistant_message" || type == "approval_request" || type == "user_input_request") {
        out.add(item)
        continue
      }
      val runItems = byRun[runId].orEmpty()
      val workItems =
        runItems.filter {
          val ty = it.string("type")
          ty != "user_message" && ty != "assistant_message" && ty != "approval_request" && ty != "user_input_request"
        }
      if (workItems.size < 3) {
        out.add(item)
        continue
      }
      if (deferredRunHandled.add(runId)) {
        val anchor = workItems.first()
        val lastOrd = workItems.last().long("ordinal") ?: 0L
        val cursor = "work:${t.id}:$runId"
        t.deferredCursors[cursor] = workItems
        val deferredMeta =
          linkedMapOf<String, JsonElement>(
            "cursor" to JsonPrimitive(cursor),
            "itemCount" to JsonPrimitive(workItems.size),
            "lastOrdinal" to JsonPrimitive(lastOrd),
          )
        if (deferTurns) deferredMeta["deferredTurn"] = JsonPrimitive(true)
        out.add(JsonObject(anchor + ("deferredWork" to JsonObject(deferredMeta))))
      }
    }
    return out
  }

  internal fun buildHistoryPage(threadId: String, query: Map<String, String>): JsonObject? {
    val cursor = query["cursor"] ?: return null
    val view = query["view"] ?: "activity"
    val compactIds = query["compactIds"] == "1"
    val dedupeBodies = query["dedupeBodies"] == "1"
    val compactItemBodies = query["compactItemBodies"] == "1"
    val deferWork = query["deferWork"] == "1"
    val deferTurns = query["deferTurns"] == "1"

    synchronized(this) {
      val t = threadData[threadId] ?: return null
      if (view == "work") {
        val workItems = t.deferredCursors[cursor] ?: return null
        val compacted = if (compactItemBodies) workItems.map(::compactTurnItemBody) else workItems
        val subIds = compacted.mapNotNullTo(HashSet()) { it.string("subagentId") }
        val subs = (if (compactItemBodies) t.subagents.map(::compactSubagentRecord) else t.subagents).filter { it.string("id") in subIds }
        val subById = subs.associateBy { it.string("id")!! }
        val finalItems = if (dedupeBodies) compacted.map { dedupeItemBody(it, emptyMap(), subById) } else compacted
        val rows =
          finalItems.mapIndexed { idx, item ->
            JsonObject(
              mapOf(
                "position" to JsonPrimitive(idx),
                "visibility" to JsonPrimitive("local"),
                "sourceThreadId" to JsonPrimitive(t.id),
                "sourceItemId" to JsonPrimitive(item.string("id")!!),
                "item" to item,
              )
            )
          }
        val pageMap =
          linkedMapOf<String, JsonElement>(
            "snapshotSequence" to JsonPrimitive(t.sequence),
            "items" to JsonArray(rows),
            "nextCursor" to JsonNull,
            "hasMoreHistory" to JsonPrimitive(false),
            "subagents" to JsonArray(subs),
            "messages" to JsonArray(emptyList()),
            "deferredTurn" to JsonPrimitive(true),
          )
        var pageObj = JsonObject(pageMap)
        if (compactIds) {
          val (interned, table) = internRecordIds(pageObj)
          pageObj = JsonObject(interned + ("ids" to JsonArray(table)))
        }
        return pageObj
      }

      if (simulateHostLatency) preciseSleepMs(if (deferWork) 25 else 180)
      val beforeOrd = cursor.removePrefix("cursor:").toLongOrNull() ?: return null
      val olderAll = t.turnItems.filter { (it.long("ordinal") ?: 0L) < beforeOrd }
      val userIndices = olderAll.indices.filter { olderAll[it].string("type") == "user_message" }
      val pageStart = if (userIndices.size > 40) userIndices[userIndices.size - 40] else 0
      val rawPage = olderAll.subList(pageStart, olderAll.size)
      val hasMore = pageStart > 0
      val nextCursor = if (hasMore) "cursor:${rawPage.first().long("ordinal")}" else null

      val deferred = if (deferWork) deferCompletedWork(t, rawPage, deferTurns) else rawPage
      val compacted = if (compactItemBodies) deferred.map(::compactTurnItemBody) else deferred
      val msgIds = compacted.mapNotNullTo(HashSet()) { it.string("messageId") }
      val msgs = t.messages.filter { it.string("id") in msgIds }
      val subIds = compacted.mapNotNullTo(HashSet()) { it.string("subagentId") }
      val subs = (if (compactItemBodies) t.subagents.map(::compactSubagentRecord) else t.subagents).filter { it.string("id") in subIds }
      val msgById = msgs.associate { it.string("id")!! to (it.string("text") ?: "") }
      val subById = subs.associateBy { it.string("id")!! }
      val finalItems = if (dedupeBodies) compacted.map { dedupeItemBody(it, msgById, subById) } else compacted
      val rows =
        finalItems.mapIndexed { idx, item ->
          JsonObject(
            mapOf(
              "position" to JsonPrimitive(idx),
              "visibility" to JsonPrimitive("local"),
              "sourceThreadId" to JsonPrimitive(t.id),
              "sourceItemId" to JsonPrimitive(item.string("id")!!),
              "item" to item,
            )
          )
        }
      var pageObj =
        JsonObject(
          mapOf(
            "snapshotSequence" to JsonPrimitive(t.sequence),
            "items" to JsonArray(rows),
            "nextCursor" to (nextCursor?.let(::JsonPrimitive) ?: JsonNull),
            "hasMoreHistory" to JsonPrimitive(hasMore),
            "messages" to JsonArray(msgs),
            "subagents" to JsonArray(subs),
          )
        )
      if (compactIds) {
        val (interned, table) = internRecordIds(pageObj)
        pageObj = JsonObject(interned + ("ids" to JsonArray(table)))
      }
      return pageObj
    }
  }


  private fun compactTurnItemBody(item: JsonObject): JsonObject =
    when (item.string("type")) {
      "reasoning" -> {
        val text = item.string("text") ?: ""
        if (item.bool("streaming") != true && text.length > 240) {
          JsonObject(item + mapOf("text" to JsonPrimitive(text.take(199) + "…"), "textOmitted" to JsonPrimitive(true)))
        } else item
      }
      "subagent" -> compactSubagentRecord(item)
      else -> item
    }

  private fun compactSubagentRecord(sub: JsonObject): JsonObject {
    if (sub.string("status") != "completed") return sub
    val prompt = sub.string("prompt") ?: ""
    val result = sub.string("result")
    val updates = linkedMapOf<String, JsonElement>()
    if (prompt.length > 280) {
      updates["prompt"] = JsonPrimitive("")
      updates["promptOmitted"] = JsonPrimitive(true)
    }
    if (result != null && result.length > 320) {
      updates["result"] = JsonPrimitive(result.take(319) + "…")
      updates["resultOmitted"] = JsonPrimitive(true)
    }
    return if (updates.isEmpty()) sub else JsonObject(sub + updates)
  }

  private fun dedupeItemBody(item: JsonObject, msgText: Map<String, String>, subs: Map<String, JsonObject>): JsonObject =
    when (item.string("type")) {
      "user_message", "assistant_message" -> {
        val mid = item.string("messageId")
        val text = item.string("text") ?: ""
        if (text.isNotEmpty() && mid != null && msgText[mid] == text) {
          JsonObject(item + mapOf("text" to JsonPrimitive(""), "textOmitted" to JsonPrimitive(true)))
        } else item
      }
      "subagent" -> {
        val sid = item.string("subagentId")
        val prev = sid?.let { subs[it] } ?: return item
        val updates = linkedMapOf<String, JsonElement>()
        if ((item.string("prompt") ?: "").isNotEmpty() && prev.string("prompt") == item.string("prompt")) {
          updates["prompt"] = JsonPrimitive("")
          updates["promptOmitted"] = JsonPrimitive(true)
        }
        if (item["result"] != null && item["result"] != JsonNull && prev["result"] == item["result"]) {
          updates["result"] = JsonNull
          updates["resultOmitted"] = JsonPrimitive(true)
        }
        if (updates.isEmpty()) item else JsonObject(item + updates)
      }
      else -> item
    }

  private fun internRecordIds(container: JsonObject): Pair<JsonObject, List<JsonElement>> {
    val ids = ArrayList<JsonElement>()
    val index = HashMap<String, Int>()
    fun ref(value: JsonElement): JsonElement {
      val prim = value as? JsonPrimitive ?: return value
      if (!prim.isString) return value
      val key = prim.content
      val pos = index.getOrPut(key) { ids.size.also { ids.add(prim) } }
      return JsonPrimitive(pos)
    }
    fun internRecord(record: JsonObject): JsonObject {
      val out = LinkedHashMap<String, JsonElement>(record.size * 2)
      for ((k, v) in record) {
        out[k] =
          when {
            k == "id" || k.endsWith("Id") -> ref(v)
            k.endsWith("Ids") && v is JsonArray -> JsonArray(v.map(::ref))
            k == "item" && v is JsonObject -> internRecord(v)
            else -> v
          }
      }
      return JsonObject(out)
    }
    val out = LinkedHashMap<String, JsonElement>(container.size * 2)
    for ((k, v) in container) {
      out[k] =
        when (v) {
          is JsonArray -> JsonArray(v.map { if (it is JsonObject) internRecord(it) else it })
          is JsonObject -> internRecord(v)
          else -> v
        }
    }
    return JsonObject(out) to ids
  }

  private fun compactThreadShell(row: JsonObject): JsonObject {
    val out = LinkedHashMap(row)
    val nullKeys =
      listOf(
        "branch", "worktreePath", "forkedFrom", "activeProviderThreadId", "latestRunId", "latestRunRequestedAt",
        "latestRunStartedAt", "latestRunCompletedAt", "activeRunId", "activityRunStartedAt", "activityRunStatus",
        "lastError", "lastErrorClass", "lastErrorCode", "usageLimitResetAt", "pendingRuntimeRequest",
        "latestVisibleMessage", "latestUserMessageAt", "latestUserAuthoredMessageAt", "goal", "archivedAt",
        "settledOverride", "settledAt", "unsettledAt", "snoozedUntil", "snoozedAt", "limitRecovery", "pinnedAt",
        "autoSettleDisabledAt", "pinOrderKey", "lastVisitedAt", "opens", "titleRegeneration", "lastTitleRegeneration", "deletedAt",
      )
    for (k in nullKeys) if (out[k] == JsonNull) out.remove(k)
    val scalarDefaults =
      mapOf(
        "createdBy" to JsonPrimitive("user"),
        "creationSource" to JsonPrimitive("web"),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "latestRunStopRequested" to JsonPrimitive(false),
        "latestRunBackgroundWake" to JsonPrimitive(false),
        "latestRunQuiet" to JsonPrimitive(false),
        "blockedOnThreadWait" to JsonPrimitive(false),
        "status" to JsonPrimitive("idle"),
        "pendingGuestMessageCount" to JsonPrimitive(0),
        "hasActionableProposedPlan" to JsonPrimitive(false),
        "itemCount" to JsonPrimitive(0),
      )
    for ((k, def) in scalarDefaults) if (out[k] == def) out.remove(k)
    for (k in listOf("pendingBackgroundTasks", "providerInstanceHistory")) {
      val v = out[k]
      if (v is JsonArray && v.isEmpty()) out.remove(k)
    }
    val modelSel = out["modelSelection"] as? JsonObject
    if (modelSel?.string("instanceId") != null && row.string("providerInstanceId") == modelSel.string("instanceId")) {
      out.remove("providerInstanceId")
    }
    val itemCount = row.long("itemCount") ?: 0L
    if (row.long("visibleItemCount") == itemCount) out.remove("visibleItemCount")
    val baseline = row.string("settledAt") ?: row.string("createdAt")
    if (baseline != null && row.string("updatedAt") == baseline) out.remove("updatedAt")
    val lineage = out["lineage"] as? JsonObject
    if (lineage != null) {
      val clean = LinkedHashMap(lineage)
      if (clean["parentThreadId"] == JsonNull) clean.remove("parentThreadId")
      if (clean["relationshipToParent"] == JsonNull) clean.remove("relationshipToParent")
      if (lineage.string("rootThreadId") == row.string("id")) clean.remove("rootThreadId")
      if (clean.isEmpty()) out.remove("lineage") else out["lineage"] = JsonObject(clean)
    }
    return JsonObject(out)
  }

  private fun compactProjectShell(row: JsonObject): JsonObject {
    val out = LinkedHashMap(row)
    if (out["defaultModelSelection"] == JsonNull) out.remove("defaultModelSelection")
    val scripts = out["scripts"]
    if (scripts is JsonArray && scripts.isEmpty()) out.remove("scripts")
    if (row.string("createdAt") != null && row.string("updatedAt") == row.string("createdAt")) out.remove("updatedAt")
    return JsonObject(out)
  }

  private fun internShellStrings(container: JsonObject): Pair<JsonObject, List<String>> {
    val counts = HashMap<String, Int>()
    fun observe(el: JsonElement?) {
      val s = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
      if (s.length >= 2) counts[s] = (counts[s] ?: 0) + 1
    }
    val projKeys = listOf("id", "workspaceRoot")
    val threadKeys = listOf("id", "projectId", "providerInstanceId", "branch", "worktreePath", "activeProviderThreadId", "latestRunId", "activeRunId")
    fun observeModel(el: JsonElement?) {
      val o = el as? JsonObject ?: return
      observe(o["instanceId"])
      observe(o["model"])
    }
    (container["projects"] as? JsonArray)?.forEach { p ->
      val o = p as? JsonObject ?: return@forEach
      for (k in projKeys) observe(o[k])
      observeModel(o["defaultModelSelection"])
    }
    fun observeThreads(arr: JsonArray?) {
      arr?.forEach { t ->
        val o = t as? JsonObject ?: return@forEach
        for (k in threadKeys) observe(o[k])
        observeModel(o["modelSelection"])
        (o["lineage"] as? JsonObject)?.let { l ->
          observe(l["parentThreadId"])
          observe(l["rootThreadId"])
        }
        (o["providerInstanceHistory"] as? JsonArray)?.forEach(::observe)
      }
    }
    observeThreads(container["threads"] as? JsonArray)
    observeThreads(container["archivedThreads"] as? JsonArray)
    ((container["olderSettled"] as? JsonObject)?.get("counts") as? JsonArray)?.forEach { c ->
      observe((c as? JsonObject)?.get("projectId"))
    }
    (container["counts"] as? JsonArray)?.forEach { c ->
      observe((c as? JsonObject)?.get("projectId"))
    }

    val ids = ArrayList<String>()
    val index = HashMap<String, Int>()
    fun ref(el: JsonElement): JsonElement {
      val prim = el as? JsonPrimitive ?: return el
      if (!prim.isString) return el
      val s = prim.content
      if ((counts[s] ?: 0) < 2) return el
      val pos = index.getOrPut(s) { ids.size.also { ids.add(s) } }
      return JsonPrimitive(pos)
    }
    fun internModel(el: JsonElement?): JsonElement? {
      val o = el as? JsonObject ?: return el
      val m = LinkedHashMap(o)
      m["instanceId"]?.let { m["instanceId"] = ref(it) }
      m["model"]?.let { m["model"] = ref(it) }
      return JsonObject(m)
    }
    fun internProject(o: JsonObject): JsonObject {
      val m = LinkedHashMap(o)
      for (k in projKeys) m[k]?.let { m[k] = ref(it) }
      if ("defaultModelSelection" in m) internModel(m["defaultModelSelection"])?.let { m["defaultModelSelection"] = it }
      return JsonObject(m)
    }
    fun internThread(o: JsonObject): JsonObject {
      val m = LinkedHashMap(o)
      for (k in threadKeys) m[k]?.let { m[k] = ref(it) }
      if ("modelSelection" in m) internModel(m["modelSelection"])?.let { m["modelSelection"] = it }
      (m["lineage"] as? JsonObject)?.let { l ->
        val lm = LinkedHashMap(l)
        lm["parentThreadId"]?.let { lm["parentThreadId"] = ref(it) }
        lm["rootThreadId"]?.let { lm["rootThreadId"] = ref(it) }
        m["lineage"] = JsonObject(lm)
      }
      (m["providerInstanceHistory"] as? JsonArray)?.let { arr -> m["providerInstanceHistory"] = JsonArray(arr.map(::ref)) }
      return JsonObject(m)
    }
    val out = LinkedHashMap(container)
    (out["projects"] as? JsonArray)?.let { arr -> out["projects"] = JsonArray(arr.map { if (it is JsonObject) internProject(it) else it }) }
    (out["threads"] as? JsonArray)?.let { arr -> out["threads"] = JsonArray(arr.map { if (it is JsonObject) internThread(it) else it }) }
    (out["archivedThreads"] as? JsonArray)?.let { arr -> out["archivedThreads"] = JsonArray(arr.map { if (it is JsonObject) internThread(it) else it }) }
    (out["olderSettled"] as? JsonObject)?.let { os ->
      val om = LinkedHashMap(os)
      (om["counts"] as? JsonArray)?.let { arr ->
        om["counts"] = JsonArray(arr.map { c -> if (c is JsonObject && "projectId" in c) JsonObject(c + ("projectId" to ref(c["projectId"]!!))) else c })
      }
      out["olderSettled"] = JsonObject(om)
    }
    (out["counts"] as? JsonArray)?.let { arr ->
      out["counts"] = JsonArray(arr.map { c -> if (c is JsonObject && "projectId" in c) JsonObject(c + ("projectId" to ref(c["projectId"]!!))) else c })
    }
    return JsonObject(out) to ids
  }


  private fun makeShellThread(
    id: String,
    projectId: String,
    title: String,
    createdAt: String,
    updatedAt: String,
    pinned: Boolean,
    settledAt: String?,
    archivedAt: String?,
    isSubagent: Boolean,
    parentId: String?,
    pendingApproval: Boolean,
    unread: Boolean,
    itemCount: Int,
  ): JsonObject =
    JsonObject(
      mapOf(
        "createdBy" to JsonPrimitive("user"),
        "creationSource" to JsonPrimitive("web"),
        "id" to JsonPrimitive(id),
        "projectId" to JsonPrimitive(projectId),
        "title" to JsonPrimitive(title),
        "providerInstanceId" to JsonPrimitive("codex"),
        "modelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5.4"))),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "branch" to JsonPrimitive("main"),
        "worktreePath" to JsonNull,
        "lineage" to
          JsonObject(
            mapOf(
              "parentThreadId" to (parentId?.let(::JsonPrimitive) ?: JsonNull),
              "relationshipToParent" to (if (isSubagent) JsonPrimitive("subagent") else JsonNull),
              "rootThreadId" to JsonPrimitive(parentId ?: id),
            )
          ),
        "forkedFrom" to JsonNull,
        "activeProviderThreadId" to JsonNull,
        "latestRunId" to JsonPrimitive("$id-run-last"),
        "latestRunRequestedAt" to JsonPrimitive(createdAt),
        "latestRunStartedAt" to JsonPrimitive(createdAt),
        "latestRunCompletedAt" to JsonPrimitive(updatedAt),
        "latestRunStopRequested" to JsonPrimitive(false),
        "latestRunBackgroundWake" to JsonPrimitive(false),
        "latestRunQuiet" to JsonPrimitive(false),
        "activeRunId" to JsonNull,
        "activityRunStartedAt" to JsonNull,
        "activityRunStatus" to JsonNull,
        "blockedOnThreadWait" to JsonPrimitive(false),
        "status" to JsonPrimitive(if (pendingApproval) "waiting" else "idle"),
        "lastError" to JsonNull,
        "lastErrorClass" to JsonNull,
        "lastErrorCode" to JsonNull,
        "usageLimitResetAt" to JsonNull,
        "pendingRuntimeRequest" to
          if (pendingApproval) JsonObject(mapOf("id" to JsonPrimitive("$id-req-pending"), "kind" to JsonPrimitive("command"), "createdAt" to JsonPrimitive(updatedAt)))
          else JsonNull,
        "pendingGuestMessageCount" to JsonPrimitive(0),
        "latestVisibleMessage" to JsonObject(mapOf("role" to JsonPrimitive("assistant"), "text" to JsonPrimitive("Finished updating $title with verified checks and clean output."))),
        "latestUserMessageAt" to JsonPrimitive(createdAt),
        "latestUserAuthoredMessageAt" to JsonPrimitive(createdAt),
        "hasActionableProposedPlan" to JsonPrimitive(false),
        "pendingBackgroundTasks" to JsonArray(emptyList()),
        "providerInstanceHistory" to JsonArray(emptyList()),
        "goal" to JsonNull,
        "itemCount" to JsonPrimitive(itemCount),
        "visibleItemCount" to JsonPrimitive(itemCount),
        "createdAt" to JsonPrimitive(createdAt),
        "updatedAt" to JsonPrimitive(updatedAt),
        "archivedAt" to (archivedAt?.let(::JsonPrimitive) ?: JsonNull),
        "settledOverride" to (if (settledAt != null) JsonPrimitive("settled") else JsonNull),
        "settledAt" to (settledAt?.let(::JsonPrimitive) ?: JsonNull),
        "unsettledAt" to JsonNull,
        "snoozedUntil" to JsonNull,
        "snoozedAt" to JsonNull,
        "limitRecovery" to JsonNull,
        "pinnedAt" to (if (pinned) JsonPrimitive(updatedAt) else JsonNull),
        "autoSettleDisabledAt" to JsonNull,
        "pinOrderKey" to JsonNull,
        "lastVisitedAt" to JsonPrimitive(if (unread) UNREAD_VISIT else READ_VISIT),
        "opens" to JsonNull,
        "titleRegeneration" to JsonNull,
        "lastTitleRegeneration" to JsonNull,
        "deletedAt" to JsonNull,
      )
    )

  private fun makeRun(id: String, threadId: String, ordinal: Long, status: String, ts: String, userMessageId: String, completedAt: String = ts) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "ordinal" to JsonPrimitive(ordinal),
        "status" to JsonPrimitive(status),
        "userMessageId" to JsonPrimitive(userMessageId),
        "providerInstanceId" to JsonPrimitive("codex"),
        "requestedAt" to JsonPrimitive(ts),
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to if (status == "completed") JsonPrimitive(completedAt) else JsonNull,
      )
    )

  private fun makeMessage(id: String, threadId: String, runId: String, role: String, text: String, streaming: Boolean, ts: String) =
    JsonObject(
      mapOf(
        "createdBy" to JsonPrimitive(if (role == "user") "user" else "agent"),
        "creationSource" to JsonPrimitive("provider"),
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "role" to JsonPrimitive(role),
        "text" to JsonPrimitive(text),
        "attachments" to JsonArray(emptyList()),
        "streaming" to JsonPrimitive(streaming),
        "createdAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
      )
    )

  private fun makeUserItem(id: String, threadId: String, runId: String, msgId: String, text: String, ord: Long, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive("completed"),
        "title" to JsonNull,
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
        "createdBy" to JsonPrimitive("user"),
        "creationSource" to JsonPrimitive("web"),
        "type" to JsonPrimitive("user_message"),
        "messageId" to JsonPrimitive(msgId),
        "text" to JsonPrimitive(text),
        "attachments" to JsonArray(emptyList()),
        "inputIntent" to JsonPrimitive("turn_start"),
      )
    )

  private fun makeAssistantItem(id: String, threadId: String, runId: String, msgId: String, text: String, ord: Long, ts: String, streaming: Boolean = false) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive(if (streaming) "running" else "completed"),
        "title" to JsonNull,
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to if (streaming) JsonNull else JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
        "type" to JsonPrimitive("assistant_message"),
        "messageId" to JsonPrimitive(msgId),
        "text" to JsonPrimitive(text),
        "streaming" to JsonPrimitive(streaming),
        "phase" to JsonPrimitive("final_answer"),
      )
    )

  private fun makeCommandItem(id: String, threadId: String, runId: String, command: String, ord: Long, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive("completed"),
        "title" to JsonPrimitive("Run shell command"),
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
        "type" to JsonPrimitive("command_execution"),
        "input" to JsonPrimitive(command),
        "exitCode" to JsonPrimitive(0),
      )
    )

  private fun makeReasoningItem(id: String, threadId: String, runId: String, text: String, ord: Long, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive("completed"),
        "title" to JsonNull,
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
        "type" to JsonPrimitive("reasoning"),
        "text" to JsonPrimitive(text),
        "streaming" to JsonPrimitive(false),
      )
    )

  private fun makeSubagentRecord(id: String, threadId: String, runId: String, title: String, prompt: String, result: String, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "status" to JsonPrimitive("completed"),
        "title" to JsonPrimitive(title),
        "childThreadId" to JsonPrimitive("$id-child"),
        "prompt" to JsonPrimitive(prompt),
        "result" to JsonPrimitive(result),
        "providerInstanceId" to JsonPrimitive("codex"),
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
      )
    )

  private fun makeSubagentItem(id: String, threadId: String, runId: String, subId: String, title: String, prompt: String, result: String, ord: Long, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonPrimitive(subId),
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive("completed"),
        "title" to JsonPrimitive(title),
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonPrimitive(ts),
        "updatedAt" to JsonPrimitive(ts),
        "type" to JsonPrimitive("subagent"),
        "subagentId" to JsonPrimitive(subId),
        "origin" to JsonPrimitive("provider_native"),
        "childThreadId" to JsonPrimitive("$subId-child"),
        "prompt" to JsonPrimitive(prompt),
        "result" to JsonPrimitive(result),
        "providerInstanceId" to JsonPrimitive("codex"),
      )
    )

  private fun makeApprovalRequest(id: String, threadId: String, runId: String, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeRequestRef" to JsonNull,
        "kind" to JsonPrimitive("command"),
        "status" to JsonPrimitive("pending"),
        "responseCapability" to JsonObject(mapOf("type" to JsonPrimitive("live"), "providerSessionId" to JsonPrimitive("ps-$threadId"))),
        "createdAt" to JsonPrimitive(ts),
        "resolvedAt" to JsonNull,
      )
    )

  private fun makeApprovalItem(id: String, threadId: String, runId: String, reqId: String, ord: Long, ts: String) =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "threadId" to JsonPrimitive(threadId),
        "runId" to JsonPrimitive(runId),
        "nodeId" to JsonNull,
        "providerThreadId" to JsonPrimitive("pth-$threadId"),
        "providerTurnId" to JsonPrimitive("pturn-$runId"),
        "nativeItemRef" to JsonNull,
        "parentItemId" to JsonNull,
        "ordinal" to JsonPrimitive(ord),
        "status" to JsonPrimitive("waiting"),
        "title" to JsonPrimitive("Approve shell command"),
        "startedAt" to JsonPrimitive(ts),
        "completedAt" to JsonNull,
        "updatedAt" to JsonPrimitive(ts),
        "type" to JsonPrimitive("approval_request"),
        "requestId" to JsonPrimitive(reqId),
        "requestKind" to JsonPrimitive("command"),
        "prompt" to JsonPrimitive("rm -rf build/cache"),
        "options" to
          JsonArray(
            listOf(
              JsonObject(mapOf("decision" to JsonPrimitive("accept"), "label" to JsonPrimitive("Allow"))),
              JsonObject(mapOf("decision" to JsonPrimitive("decline"), "label" to JsonPrimitive("Decline"))),
            )
          ),
      )
    )

  private fun wrapEvent(seq: Long, type: String, threadId: String, occurredAt: String, payload: JsonObject) =
    JsonObject(
      mapOf(
        "kind" to JsonPrimitive("event"),
        "sequence" to JsonPrimitive(seq),
        "event" to
          JsonObject(
            mapOf(
              "id" to JsonPrimitive("ev-$seq"),
              "type" to JsonPrimitive(type),
              "threadId" to JsonPrimitive(threadId),
              "occurredAt" to JsonPrimitive(occurredAt),
              "payload" to payload,
            )
          ),
      )
    )


  private fun deflateMessage(deflater: Deflater, raw: ByteArray): ByteArray {
    deflater.setInput(raw)
    val bos = ByteArrayOutputStream(raw.size / 2 + 64)
    val buf = ByteArray(4096)
    while (true) {
      val n = deflater.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH)
      if (n <= 0) break
      bos.write(buf, 0, n)
    }
    val out = bos.toByteArray()
    return if (out.size >= 4 && out[out.size - 4] == 0.toByte() && out[out.size - 3] == 0.toByte() && out[out.size - 2] == (-1).toByte() && out[out.size - 1] == (-1).toByte()) {
      out.copyOf(out.size - 4)
    } else out
  }

  private fun inflateMessage(inflater: Inflater, compressed: ByteArray): ByteArray {
    val withTail = ByteArray(compressed.size + 4)
    System.arraycopy(compressed, 0, withTail, 0, compressed.size)
    withTail[compressed.size] = 0
    withTail[compressed.size + 1] = 0
    withTail[compressed.size + 2] = (-1).toByte()
    withTail[compressed.size + 3] = (-1).toByte()
    inflater.setInput(withTail)
    val bos = ByteArrayOutputStream(compressed.size * 3)
    val buf = ByteArray(4096)
    while (!inflater.needsInput()) {
      val n = inflater.inflate(buf)
      if (n > 0) bos.write(buf, 0, n) else break
    }
    return bos.toByteArray()
  }

  private fun writeWsFrame(output: OutputStream, opcode: Int, rsv1: Boolean, payload: ByteArray) {
    wsTxFrameHeaderBytes.addAndGet(frameBytes(payload.size, masked = false) - payload.size)
    val first = 0x80 or (if (rsv1) 0x40 else 0) or (opcode and 0x0F)
    output.write(first)
    val len = payload.size
    when {
      len <= 125 -> output.write(len)
      len <= 65535 -> {
        output.write(126)
        output.write((len ushr 8) and 0xFF)
        output.write(len and 0xFF)
      }
      else -> {
        output.write(127)
        val l = len.toLong()
        for (shift in 56 downTo 0 step 8) output.write(((l ushr shift) and 0xFF).toInt())
      }
    }
    output.write(payload)
    output.flush()
  }

  private fun readLine(input: BufferedInputStream): String? {
    val bos = ByteArrayOutputStream()
    var prev = -1
    while (true) {
      val b = input.read()
      if (b < 0) return if (bos.size() == 0) null else bos.toString("UTF-8")
      if (b == '\n'.code) {
        val bytes = bos.toByteArray()
        val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
        return String(bytes, 0, end, Charsets.UTF_8)
      }
      bos.write(b)
      prev = b
    }
  }

  private fun parseQuery(q: String): Map<String, String> {
    if (q.isEmpty()) return emptyMap()
    val map = LinkedHashMap<String, String>()
    for (part in q.split('&')) {
      val eq = part.indexOf('=')
      if (eq > 0) {
        map[URLDecoder.decode(part.substring(0, eq), "UTF-8")] = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
      }
    }
    return map
  }

  private fun isoAt(epochMs: Long): String = ISO.format(java.time.Instant.ofEpochMilli(epochMs))

  companion object {
    const val FRAME_PART_CHARS = 48 * 1024
    const val DERIVE_THREAD = "t-derive-3000"

    private fun preciseSleepMs(ms: Long) = waitUntil(System.nanoTime() + ms * 1_000_000L)

    /** Before every seeded thread's first activity. */
    const val UNREAD_VISIT = "2025-12-14T00:00:00.000Z"

    /** After every seeded activity, which ends near 11:26, and before the first mutation at 12:00. */
    const val READ_VISIT = "2025-12-15T11:50:00.000Z"
    private val ISO: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)
  }

  override fun close() {
    running.set(false)
    runCatching { serverSocket.close() }
    for (s in connections) runCatching { s.close() }
    connections.clear()
    runCatching { acceptThread.join(1_000) }
  }
}
