package dev.deepu.fast.core.terminal

import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private class Chunk(val text: String, val start: Int, val end: Int) {
  inline fun read(event: (JsonReader) -> Unit) {
    val reader = JsonReader(text, start, end)
    reader.beginArray()
    while (reader.nextElement()) event(reader)
    reader.expectEnd()
  }
}

private class UnexpectedEnd : Exception("terminal stream ended unexpectedly")

private suspend fun SessionPort.consume(
  tag: String,
  payload: String,
  process: suspend (List<Chunk>) -> Boolean,
) {
  val chunks = Channel<Chunk>(WireSession.MAX_ACK_WINDOW * 2)
  val stream = subscribe(tag, payload, object : StreamSink {
    override fun chunk(text: String, start: Int, end: Int) {
      if (!chunks.trySend(Chunk(text, start, end)).isSuccess) chunks.close(WireFault("terminal stream overflow"))
    }

    override fun ended(end: StreamEnd) {
      chunks.close(when (end) {
        is StreamEnd.Refused -> WireFault(end.detail)
        StreamEnd.Completed -> UnexpectedEnd()
        StreamEnd.Lost -> null
      })
    }
  })
  try {
    var first = true
    val batch = ArrayList<Chunk>()
    for (chunk in chunks) {
      batch.add(chunk)
      while (batch.size < WireSession.MAX_ACK_WINDOW) batch.add(chunks.tryReceive().getOrNull() ?: break)
      val more = process(batch)
      if (first) {
        stream.caughtUp()
        first = false
      }
      repeat(batch.size) { stream.ack() }
      batch.clear()
      if (!more) return
    }
  } finally {
    chunks.cancel()
    stream.cancel()
  }
}

class TerminalHost internal constructor(
  private val sessions: StateFlow<SessionPort?>,
  private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
  private val approval: StateFlow<SessionIdentity?>? = null,
) {
  fun confirmed(identity: StateFlow<SessionIdentity?>) = TerminalHost(sessions, dispatcher, identity)

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  internal fun current(port: SessionPort) = sessions.value === port && !port.ended.isCompleted &&
    (approval == null || port.info.isCompleted && !port.info.isCancelled && approval.value === port.info.getCompleted().identity)

  internal val streams: Flow<SessionPort?> = if (approval == null) sessions else
    sessions.combine(approval) { port, _ -> port?.takeIf(::current) }.distinctUntilChanged()

  fun list(): Flow<TerminalList> = channelFlow {
    streams.collectLatest { port ->
      var latest: TerminalList? = null
      port?.consume("subscribeTerminalMetadata", "{}") { batch ->
        for (chunk in batch) chunk.read { latest = TerminalCodec.metadata(it, latest) }
        latest?.let { send(it) }
        true
      }
    }
  }.flowOn(dispatcher)

  private fun current() = checkNotNull(sessions.value?.takeIf(::current)) { "terminal host offline" }

  suspend fun open(key: TerminalKey, launch: TerminalLaunch): TerminalReplay {
    val port = current()
    return port.guardedCall("terminal.open", TerminalCodec.open(key, launch), { TerminalCodec.replay(it) }) { current(port) }
      .also { if (it.summary.key != key) throw WireFault("wrong terminal opened") }
  }

  suspend fun stopDevServer(pid: Int, port: Int) {
    val host = current()
    host.guardedCall("preview.stopLocalServer", TerminalCodec.stopDevServer(pid, port), { Unit }) { current(host) }
  }

  fun attach(scope: CoroutineScope, key: TerminalKey, launch: TerminalLaunch = TerminalLaunch()) =
    TerminalSession(scope, this, dispatcher, key, launch.copy(env = launch.env?.toMap()))

  fun observe(scope: CoroutineScope, key: TerminalKey) = TerminalSession(scope, this, dispatcher, key, null)
}

data class TerminalFrame(
  val screen: TerminalSnapshot,
  val summary: TerminalSummary? = null,
  val connected: Boolean = false,
  val bracketedPaste: Boolean = false,
  val error: String? = null,
)

class TerminalSession internal constructor(
  private val scope: CoroutineScope,
  private val host: TerminalHost,
  private val dispatcher: CoroutineDispatcher,
  val key: TerminalKey,
  private val launch: TerminalLaunch?,
) {
  private class Target(val port: SessionPort, val expectedPid: Int?)

  private class PendingWrite(
    val bound: Target,
    val text: String,
    val paste: Boolean,
    val done: CompletableDeferred<Unit> = CompletableDeferred(),
    @Volatile var cancelled: Boolean = false,
  )

  private val grid = TerminalGrid(launch?.size?.cols ?: 80, launch?.size?.rows ?: 24)
  private val parser = AnsiParser(grid)
  private val drawing = Mutex()
  private val writing = Mutex()
  private val pendingLock = Mutex()
  private val pendingWrites = ArrayDeque<PendingWrite>()
  private val frames = MutableStateFlow(TerminalFrame(grid.snapshot()))
  val state = frames.asStateFlow()
  val readOnly = launch == null

  private var generation: String? = null
  private var sequence: Long? = null
  private var summary: TerminalSummary? = null
  private var error: String? = null
  private var attempted = false
  private var conditional = false
  private var sharedSize = false
  private var offset = 0
  private var lastPublish: TimeMark? = null
  private var windowOutputChars = 0
  private var pendingConnected = false
  private var pendingFlush: Job? = null
  @Volatile private var requestedSize = launch?.size
  @Volatile private var target: Target? = null

  private val job = scope.launch(dispatcher) {
    host.streams.collectLatest { port ->
      if (port == null || summary?.status == TerminalStatus.Closed) return@collectLatest
      var retried = false
      while (true) {
        try {
          follow(port)
          break
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (failure: Exception) {
          frames.update { it.copy(connected = false, error = failure.message) }
          if (failure !is UnexpectedEnd || retried || !host.current(port)) break
          retried = true
        } finally {
          target = null
          frames.update { it.copy(connected = false) }
        }
      }
    }
  }

  private suspend fun follow(port: SessionPort) {
    val options = if (attempted && !readOnly) TerminalLaunch(size = requestedSize) else launch?.copy(size = requestedSize)
    val payload = TerminalCodec.subscribe(key, options, attempted, generation, sequence)
    attempted = true
    val tag = if (readOnly) "terminal.observe" else "terminal.attach"
    val events = ArrayList<TerminalEvent>()
    var ready = false
    port.consume(tag, payload) { batch ->
      var cursor = generation?.takeIf { sequence != null }
      var closed = false
      for (chunk in batch) chunk.read { reader ->
        if (closed) reader.fail("event after terminal close")
        val event = TerminalCodec.event(reader, key)
        when (event) {
          is TerminalEvent.Snapshot -> {
            val replay = event.replay
            if (replay.incremental && (cursor == null || cursor != replay.sessionGeneration)) reader.fail("unexpected terminal delta")
            cursor = replay.sessionGeneration?.takeIf { replay.sequence != null }
            ready = true
          }
          TerminalEvent.Closed -> closed = true
          else -> {
            if (!ready) reader.fail("expected terminal snapshot")
            if (event is TerminalEvent.Cleared) cursor = null
          }
        }
        events.add(event)
      }
      drawing.withLock {
        var immediate = false
        var outputChars = 0
        val pasteBefore = parser.bracketedPaste
        for (event in events) {
          if (event is TerminalEvent.Output) outputChars += event.data.length else immediate = true
          apply(event)
        }
        events.clear()
        val connected = ready && !closed
        if (connected && !readOnly && target == null) target = Target(port, summary?.pid?.takeIf { conditional })
        val now = TimeSource.Monotonic.markNow()
        val elapsedMs = lastPublish?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
        val modeChanged = parser.bracketedPaste != pasteBefore
        if (immediate || modeChanged || !connected || elapsedMs >= FRAME_PACE_MS) {
          pendingFlush?.cancel()
          pendingFlush = null
          windowOutputChars = if (immediate) 0 else outputChars
          publishLocked(connected, now)
        } else {
          windowOutputChars += outputChars
          if (windowOutputChars < BURST_OUTPUT_CHARS) {
            pendingFlush?.cancel()
            pendingFlush = null
            publishLocked(connected, now)
          } else {
            pendingConnected = connected
            if (pendingFlush == null) {
              val waitMs = (FRAME_PACE_MS - elapsedMs).coerceAtLeast(1L)
              pendingFlush = scope.launch(dispatcher) {
                delay(waitMs)
                drawing.withLock {
                  pendingFlush = null
                  windowOutputChars = 0
                  publishLocked(pendingConnected, TimeSource.Monotonic.markNow())
                }
              }
            }
          }
        }
      }
      !closed
    }
  }

  private fun publishLocked(connected: Boolean, now: TimeMark) {
    val screen = grid.snapshot(offset)
    offset = screen.offset
    lastPublish = now
    frames.value = TerminalFrame(screen, summary, connected, parser.bracketedPaste, error)
  }

  private fun apply(event: TerminalEvent) {
    when (event) {
      is TerminalEvent.Snapshot -> {
        val replay = event.replay
        if (!replay.incremental) {
          parser.reset()
          offset = 0
        }
        sharedSize = replay.size != null
        (replay.size ?: requestedSize)?.let { grid.resize(it.cols, it.rows) }
        if (!replay.incremental || replay.sequence == null || replay.sequence > checkNotNull(sequence)) {
          parser.feed(replay.history)
          replay.historySequenceState?.let(parser::skipContinuation)
          sequence = replay.sequence
        }
        generation = replay.sessionGeneration
        conditional = replay.supportsConditionalWrites
        target = null
        summary = replay.summary
        error = replay.error
      }
      is TerminalEvent.Output -> {
        if (event.sequence != null && event.sequence <= (sequence ?: -1L)) return
        parser.feed(event.data)
        if (event.sequence != null) sequence = event.sequence
        error = null
      }
      is TerminalEvent.Activity -> {
        summary = summary?.copy(label = event.label, hasRunningSubprocess = event.busy)
        event.size?.let {
          sharedSize = true
          grid.resize(it.cols, it.rows)
        }
      }
      is TerminalEvent.Cleared -> {
        parser.clearHistory()
        event.pending?.let(parser::feed)
        generation = null
        sequence = null
        offset = 0
        error = null
      }
      is TerminalEvent.Exited -> {
        summary = summary?.copy(status = TerminalStatus.Exited, exitCode = event.code, exitSignal = event.signal, pid = null)
        error = null
      }
      is TerminalEvent.Error -> {
        summary = summary?.copy(status = TerminalStatus.Error)
        error = event.message
      }
      TerminalEvent.Closed -> {
        summary = summary?.copy(status = TerminalStatus.Closed, pid = null)
        generation = null
        sequence = null
        target = null
        error = null
      }
    }
  }

  suspend fun scrollTo(linesBack: Int) = withContext(dispatcher) {
    drawing.withLock {
      pendingFlush?.cancel()
      pendingFlush = null
      val screen = grid.snapshot(linesBack)
      offset = screen.offset
      lastPublish = TimeSource.Monotonic.markNow()
      frames.update { it.copy(screen = screen) }
    }
  }

  private fun current(): Target {
    check(!readOnly) { "observer cannot operate terminal" }
    return checkNotNull(target?.takeIf { valid(it) }) { "terminal detached" }
  }

  private fun valid(bound: Target) =
    job.isActive && target === bound && host.current(bound.port)

  private suspend fun Target.send(tag: String, payload: String) {
    port.guardedCall(tag, payload, { Unit }) {
      valid(this) && (tag != "terminal.write" || state.value.summary?.status == TerminalStatus.Running)
    }
  }

  private suspend fun Target.abort(bracketed: Boolean) = withContext(NonCancellable) {
    val data = if (bracketed) TerminalCodec.PASTE_END else ""
    val payload = TerminalCodec.write(key, data, WritePhase.Abort, bracketed, expectedPid)
    runCatching {
      port.guardedCall("terminal.write", payload, { Unit }) {
        host.current(port) &&
          (if (expectedPid == null) valid(this@abort) else state.value.summary?.pid == expectedPid)
      }
    }
  }

  suspend fun write(data: String) = input(data, paste = false)

  suspend fun paste(text: String) = input(text, paste = true)

  private suspend fun input(text: String, paste: Boolean) {
    if (text.isEmpty()) return
    val bound = current()
    val entry = PendingWrite(bound, text, paste)
    pendingLock.withLock { pendingWrites.addLast(entry) }
    try {
      writing.withLock {
        while (!entry.done.isCompleted) {
          val batch = ArrayList<PendingWrite>(4)
          pendingLock.withLock {
            while (pendingWrites.isNotEmpty() && pendingWrites.first().cancelled) pendingWrites.removeFirst()
            if (pendingWrites.isEmpty()) return@withLock
            val first = pendingWrites.removeFirst()
            batch.add(first)
            if (!first.paste && first.text.length < TerminalCodec.MAX_WRITE) {
              var total = first.text.length
              while (pendingWrites.isNotEmpty()) {
                val next = pendingWrites.first()
                if (next.cancelled) {
                  pendingWrites.removeFirst()
                  continue
                }
                if (next.paste || next.bound !== first.bound || total + next.text.length > TerminalCodec.MAX_WRITE) break
                pendingWrites.removeFirst()
                batch.add(next)
                total += next.text.length
              }
            }
          }
          if (batch.isEmpty()) return@withLock
          val first = batch[0]
          val combined = if (batch.size == 1) first.text else buildString {
            for (i in 0 until batch.size) append(batch[i].text)
          }
          try {
            sendInput(first.bound, combined, first.paste)
            for (i in 0 until batch.size) batch[i].done.complete(Unit)
          } catch (failure: Throwable) {
            for (i in 0 until batch.size) batch[i].done.completeExceptionally(failure)
            if (failure is CancellationException) throw failure
          }
        }
      }
    } catch (cancelled: CancellationException) {
      if (!entry.done.isCompleted) entry.cancelled = true
      throw cancelled
    }
    entry.done.await()
  }

  private suspend fun sendInput(bound: Target, text: String, paste: Boolean) {
    check(valid(bound) && state.value.summary?.status == TerminalStatus.Running) { "terminal not running" }
    val bracketed = paste && state.value.bracketedPaste
    val data = if (!paste) text else buildString {
      if (bracketed) append(TerminalCodec.PASTE_START)
      for ((i, c) in text.withIndex()) when {
        c == '\n' -> if (i == 0 || text[i - 1] != '\r') append('\r')
        c == '\r' || c == '\t' || (c >= ' ' && c.code !in 127..159) -> append(c)
        else -> append(' ')
      }
      if (bracketed) append(TerminalCodec.PASTE_END)
    }
    var start = 0
    var split = false
    try {
      while (start < data.length) {
        var end = minOf(data.length - start, TerminalCodec.MAX_WRITE) + start
        if (end < data.length && data[end - 1].isHighSurrogate()) end--
        val phase = when {
          start == 0 && end == data.length -> null
          start == 0 -> WritePhase.Start
          end == data.length -> WritePhase.End
          else -> WritePhase.Continue
        }
        split = phase != null
        bound.send("terminal.write", TerminalCodec.write(key, data.substring(start, end), phase, bracketed, bound.expectedPid))
        start = end
      }
      split = false
    } finally {
      if (split) bound.abort(bracketed)
    }
  }

  suspend fun resize(cols: Int, rows: Int) {
    val bound = current()
    val size = TerminalSize.clamped(cols, rows)
    requestedSize = size
    bound.send("terminal.resize", TerminalCodec.resize(key, size))
    withContext(dispatcher) {
      drawing.withLock {
        if (valid(bound) && !sharedSize && size == requestedSize) {
          grid.resize(size.cols, size.rows)
          frames.update { it.copy(screen = grid.snapshot(offset)) }
        }
      }
    }
  }

  suspend fun clear() = current().send("terminal.clear", TerminalCodec.clear(key))

  suspend fun close(deleteHistory: Boolean = false) {
    current().send("terminal.close", TerminalCodec.close(key, deleteHistory))
    detach()
    job.join()
    frames.update { it.copy(summary = it.summary?.copy(status = TerminalStatus.Closed, pid = null), connected = false) }
  }

  fun detach() {
    pendingFlush?.cancel()
    pendingFlush = null
    job.cancel()
  }

  private companion object {
    const val FRAME_PACE_MS = 16L
    const val BURST_OUTPUT_CHARS = 256
  }
}
