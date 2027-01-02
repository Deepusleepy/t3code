package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamAsk
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.wire.JsonReader
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

fun interface ShellHttp {
  suspend fun load(request: HttpRequest, started: () -> Unit): String?
}

private val forms = OptInSet.shipped(OptInStream.Shell)
private val fresh = SubscribeWire.shell(Seq.None, forms)
private val freshTrimmed = SubscribeWire.shell(Seq.None, forms, omitOlderDelegatedTasks = true)

internal class ConnectShell(
  private val headerGraceMs: Long = HEADER_GRACE_MS,
  private val bodyGraceMs: Long = BODY_GRACE_MS,
  private val load: suspend (started: () -> Unit) -> String?,
) {
  private val request = CompletableDeferred<StreamAsk>()
  private val socket = CompletableDeferred<(StreamAsk) -> Unit>()
  private val response = CompletableDeferred<Unit>()

  suspend fun open(
    opened: (ask: (StreamAsk) -> Unit) -> Unit,
    connect: suspend (onOpen: ((StreamAsk) -> Unit) -> Unit) -> SessionPort,
  ): SessionPort = coroutineScope {
    opened { ask ->
      if (ask.tag == SubscribeWire.SHELL) request.complete(ask)
      else launch { socket.await()(ask) }
    }
    val preload = async {
      val ask = request.await()
      if (ask.payload != fresh && ask.payload != freshTrimmed) return@async null
      val trimmed = ask.payload == freshTrimmed
      try {
        withTimeoutOrNull(20_000) { load { response.complete(Unit) }?.let { snapshot(it, trimmed) } }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        null
      }
    }
    preload.invokeOnCompletion { response.complete(Unit) }
    val session = connect { send ->
      socket.complete(send)
      launch {
        val completed = withTimeoutOrNull(bodyGraceMs) {
          if (withTimeoutOrNull(headerGraceMs) { response.await() } != null) preload.join() else null
        }
        if (completed == null) preload.cancel()
        if (request.isCompleted && (preload.isCancelled || preload.await() == null)) send(request.await())
      }
    }
    try {
      val result = select {
        preload.onJoin { if (preload.isCancelled) null else preload.await() }
        session.ended.onJoin { null }
      }
      if (result != null && session.info.await().shellMarker) LoadedSession(session, result) else session
    } catch (failure: Throwable) {
      session.close()
      throw failure
    } finally {
      preload.cancel()
    }
  }

  private fun snapshot(body: String, trimmed: Boolean): Snapshot {
    val reader = JsonReader(body)
    var sequence = Seq.None
    var log: String? = null
    var projects = false
    var threads = false
    var compactShell = false
    var idsRaw: String? = null
    var projectIdentities: String? = null
    reader.fields {
      when (it) {
        "snapshotSequence" -> sequence = Seq(readCount())
        "eventLogId" -> log = readStringOrNull()
        "projects" -> { projects = isArray(); skipValue() }
        "threads" -> { threads = isArray(); skipValue() }
        "compactShell" -> compactShell = isBoolean() && readBoolean()
        "ids" -> idsRaw = if (isArray()) readRaw() else { skipValue(); null }
        "projectIdentities" -> projectIdentities = readStringOrNull()
        else -> skipValue()
      }
    }
    reader.expectEnd()
    check(sequence.isKnown && projects && threads)
    val chunk =
      if (!compactShell && idsRaw == null) {
        """[{"kind":"snapshot","snapshot":$body}]"""
      } else {
        buildString(body.length + (idsRaw?.length ?: 0) + 64) {
          append("""[{"kind":"snapshot"""")
          if (compactShell) append(""","compactShell":true""")
          if (idsRaw != null) append(""","ids":""").append(idsRaw)
          append(""","snapshot":""").append(body).append("}]")
        }
      }
    return Snapshot(chunk, SubscribeWire.shell(sequence, forms, log, omitOlderDelegatedTasks = trimmed, knownProjectIdentities = projectIdentities))
  }

  companion object {
    const val HEADER_GRACE_MS = 30L
    const val BODY_GRACE_MS = 500L
    const val HIGH_RTT_HEADER_GRACE_MS = 600L
    const val HIGH_RTT_BODY_GRACE_MS = 4_000L
  }

  private class Snapshot(val chunk: String, val resume: String)

  @OptIn(ExperimentalAtomicApi::class)
  private class LoadedSession(private val session: SessionPort, snapshot: Snapshot) : SessionPort by session {
    private val pending = AtomicReference<Snapshot?>(snapshot)

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
      val loaded = if (tag == SubscribeWire.SHELL) pending.exchange(null) else null
      if (loaded == null || (payload != fresh && payload != freshTrimmed) || ended.isCompleted) return session.subscribe(tag, payload, sink)
      sink.chunk(loaded.chunk, 0, loaded.chunk.length)
      val stream = session.subscribe(tag, loaded.resume, sink)
      return object : StreamHandle by stream {
        private val local = AtomicBoolean(true)
        override fun ack() {
          if (!local.exchange(false)) stream.ack()
        }
      }
    }
  }
}
