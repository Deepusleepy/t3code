package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.CommandOutputFrame
import dev.deepu.fast.core.lane.wire.CommandOutputQuery
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.TurnItemQuery
import dev.deepu.fast.core.present.EvidenceKind
import dev.deepu.fast.core.present.EvidenceRef
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class EvidenceState {
  /** The host is being asked. A body, if any, is what the phone already held. */
  Loading,

  /** The body is the whole answer for the row's revision. */
  Ready,

  /** Output is arriving as the command runs. */
  Live,

  /** What the host had when it was asked, which is not the finished item this row shows. */
  Snapshot,

  /** No session has come for a while. It asks by itself once one does. */
  Offline,
  Failed,

  /** The host no longer has the item. */
  Gone,

  /** The grant may not read it. Only pairing again helps. */
  NotPermitted,
}

/** [body] stays the last one shown while a newer one loads or a fetch fails. [message] is the host's words when [state] is Failed. */
data class EvidenceModel(val body: ItemBody?, val state: EvidenceState, val message: String? = null)

/** One opened work entry's body. Nothing throws; outcomes are data in [model]. */
interface EvidenceHandle {
  val model: StateFlow<EvidenceModel>

  /** The entry as the transcript shows it now. Asks again only when its revision changed. */
  fun follow(ref: EvidenceRef)

  /** Whether the entry is on screen. Nothing is asked or streamed while it is not. */
  fun watch(visible: Boolean)

  fun retry()

  /** The body with every line the phone holds, where [model] may carry only a section's last ones. */
  suspend fun whole(): ItemBody?

  /** Idempotent. Stops any fetch or stream. */
  fun close()
}

/**
 * One host's item bodies, asked for only when a row opens and is on screen. Settled bodies are kept by
 * revision within [maxChars], newest use first, so reopening a row shows its body at once.
 *
 * A command's output has one source: the host's output stream, for a running and a finished command
 * alike, and only its last frame counts as finished. Hosts without that stream answer one request.
 * [streams] is null until the connected host has said which it is.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ItemBodies(
  private val port: HostPort,
  parent: CoroutineScope,
  private val work: CoroutineDispatcher,
  private val streams: Flow<Boolean?>,
  private val maxChars: Int = 2_000_000,
  private val maxEntries: Int = 64,
) {
  private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + work)
  private val cache = AtomicReference(LinkedHashMap<String, ItemBody>())
  private val inFront = MutableStateFlow(true)

  fun open(thread: ThreadId, item: ItemId, ref: EvidenceRef): EvidenceHandle = Opened(ref.source ?: thread, item, ref)

  /** Whether the app is in front. Behind another app every open entry stops, and resumes on return. */
  fun front(inFront: Boolean) {
    this.inFront.value = inFront
  }

  fun forgetHeld() = cache.store(LinkedHashMap())

  fun close() {
    scope.cancel()
    forgetHeld()
  }

  private fun keyOf(thread: ThreadId, item: ItemId, revision: String) = "${thread.value}\u0000${item.value}\u0000$revision"

  private fun cached(key: String): ItemBody? {
    while (true) {
      val now = cache.load()
      val body = now[key] ?: return null
      if (now.keys.last() == key) return body
      val next = LinkedHashMap(now)
      next.remove(key)
      next[key] = body
      if (cache.compareAndSet(now, next)) return body
    }
  }

  private fun remember(key: String, body: ItemBody) {
    if (body.chars > maxChars) return
    while (true) {
      val now = cache.load()
      val next = LinkedHashMap(now)
      next.remove(key)
      next[key] = body
      var total = next.values.sumOf { it.chars }
      val oldest = next.keys.iterator()
      while ((total > maxChars || next.size > maxEntries) && oldest.hasNext()) {
        val drop = oldest.next()
        if (drop == key) break
        total -= next[drop]?.chars ?: 0
        oldest.remove()
      }
      if (cache.compareAndSet(now, next)) return
    }
  }

  private inner class Opened(private val thread: ThreadId, private val item: ItemId, ref: EvidenceRef) : EvidenceHandle {
    @Volatile private var ref = ref
    @Volatile private var host: ItemBody? = if (ref.running || ref.outputExpired) null else cached(keyOf(thread, item, ref.revision))
    @Volatile private var input: BodySection? = null
    @Volatile private var streaming = false

    @Volatile private var settledAs: EvidenceRef? = null
    @Volatile private var finished: ItemBody? = null

    private val visible = MutableStateFlow(true)
    private val round = MutableStateFlow(0)
    private var answered = if (host != null) 0 else -1
    private val written = MutableStateFlow(ref.local)
    private val state = MutableStateFlow(EvidenceModel(host, if (host != null) EvidenceState.Ready else EvidenceState.Loading))
    override val model: StateFlow<EvidenceModel> = state.asStateFlow()

    private val screenLock = Mutex()
    private var screen: LiveOutput? = null

    private val job =
      scope.launch {
        launch { written.collect { args -> if (args != null) wrote(ItemBodyReader.localInput(args)) } }
        combine(round, visible, inFront) { round, visible, inFront -> if (visible && inFront) round else PAUSED }
          .distinctUntilChanged()
          .collectLatest { if (it != PAUSED && it != answered) ask(it) }
      }

    override fun follow(ref: EvidenceRef) {
      val prior = this.ref
      if (prior == ref) return
      this.ref = ref
      written.value = ref.local
      if (ref.outputExpired) show(EvidenceState.Ready)
      when {
        prior.running && !ref.running && streaming -> {
          settledAs = ref
          keepFinished()
        }
        prior.revision != ref.revision || (prior.fetches != ref.fetches && !streaming) -> round.update { it + 1 }
      }
    }

    override fun watch(visible: Boolean) {
      this.visible.value = visible
    }

    override fun retry() {
      val now = state.value.state
      if (now != EvidenceState.Loading && now != EvidenceState.Live) round.update { it + 1 }
    }

    override suspend fun whole(): ItemBody? = withContext(work) { screenLock.withLock { screen?.whole() ?: withNewestInput() } }

    override fun close() = job.cancel()

    private suspend fun ask(round: Int) {
      val ref = ref
      finished = null
      settledAs = ref.takeUnless { it.running }
      streaming = false
      val held = if (ref.running || ref.outputExpired) null else cached(keyOf(thread, item, ref.revision))
      if (held != null) {
        replaceWith(held)
        show(EvidenceState.Ready)
      } else {
        streaming = ref.kind == EvidenceKind.Command && hostStreams()
        when {
          streaming -> if (!streamedToTheEnd()) fetch(ref)
          ref.fetches -> fetch(ref)
          else -> {
            replaceWith(ItemBody.Empty)
            show(EvidenceState.Ready)
          }
        }
      }
      answered = round
    }

    private suspend fun hostStreams(): Boolean {
      var session: SessionPort? = null
      while (true) {
        session = session(session)
        val said = withTimeoutOrNull(ABILITIES_WAIT_MS) { streams.first { it != null } }
        if (said != null || !session.ended.isCompleted) return said == true
      }
    }

    private suspend fun replaceWith(body: ItemBody) =
      screenLock.withLock {
        screen = null
        host = body
      }

    private fun show(to: EvidenceState, message: String? = null) = state.update { EvidenceModel(withNewestInput(), to, message) }

    private fun wrote(args: BodySection?) {
      input = args
      state.update { it.copy(body = withNewestInput()) }
    }

    private fun withNewestInput(): ItemBody? {
      val host = if (ref.outputExpired) null else host
      val input = input
      return when {
        input == null -> host
        host == null -> ItemBody(listOf(input))
        ref.running -> ItemBody(listOf(input) + host.sections.filter { it.kind != SectionKind.Input }, host.viewedImage)
        else -> host
      }
    }

    private suspend fun session(after: SessionPort?): SessionPort {
      show(EvidenceState.Loading)
      val session = port.nextSession(after) { refused -> show(if (refused) EvidenceState.NotPermitted else EvidenceState.Offline) }
      show(EvidenceState.Loading)
      return session
    }

    private suspend fun fetch(ref: EvidenceRef) {
      streaming = false
      var session: SessionPort? = null
      while (true) {
        session = session(session)
        when (val outcome = port.callOn(session, PlainRpcs.getTurnItem, TurnItemQuery(thread, item, ref.revision))) {
          is Outcome.Ok -> return answer(ref, outcome.value.item)
          Outcome.Offline -> Unit
          Outcome.Unconfirmed -> if (port.sessions.value === session && !session.ended.isCompleted) return show(EvidenceState.Failed)
          Outcome.NotPermitted -> return show(EvidenceState.NotPermitted)
          is Outcome.Refused -> return show(EvidenceState.Failed, outcome.message)
          is Outcome.Unreadable -> return show(EvidenceState.Failed)
        }
      }
    }

    private suspend fun answer(ref: EvidenceRef, raw: String?) {
      if (raw == null) return show(EvidenceState.Gone)
      val reply = ItemBodyReader.read(raw)
      if (reply == null || reply.id != item.value) return show(EvidenceState.Failed)
      replaceWith(reply.body)
      if (!reply.running) remember(keyOf(thread, item, reply.revision), reply.body)
      show(if (!reply.running && (ref.running || reply.revision == ref.revision)) EvidenceState.Ready else EvidenceState.Snapshot)
    }

    private suspend fun streamedToTheEnd(): Boolean {
      var session: SessionPort? = null
      while (true) {
        session = session(session)
        when (listen(session)) {
          Heard.Finished -> return true
          Heard.Refused -> return false
          Heard.Lost -> Unit
        }
      }
    }

    private suspend fun listen(session: SessionPort): Heard {
      val events = Channel<Event>(WireSession.MAX_ACK_WINDOW * 2 + 2)
      val sink =
        object : StreamSink {
          override fun chunk(text: String, start: Int, end: Int) {
            if (!events.trySend(Event.Chunk(text, start, end)).isSuccess) events.close(WireFault("command output overflow"))
          }

          override fun ended(end: StreamEnd) {
            events.trySend(Event.Ended(end))
          }
        }
      val payload = StringBuilder(96).also { CommandOutputQuery(thread, item).write(it) }.toString()
      val handle = session.subscribe(TAG, payload, sink)
      try {
        var lastPublish: TimeMark? = null
        var pendingPublish = false
        var windowChunks = 0
        var windowChars = 0
        while (true) {
          val received =
            if (pendingPublish) {
              val waitMs = (LIVE_PUBLISH_MS - lastPublish!!.elapsedNow().inWholeMilliseconds).coerceAtLeast(1L)
              @OptIn(ExperimentalCoroutinesApi::class)
              select<Event?> {
                events.onReceive { it }
                onTimeout(waitMs) { null }
              }
            } else {
              events.receive()
            }
          if (received == null) {
            var publish = false
            screenLock.withLock {
              val live = screen
              if (live != null && live.changed()) {
                host = live.shown()
                publish = true
              }
            }
            pendingPublish = false
            windowChunks = 0
            windowChars = 0
            lastPublish = TimeSource.Monotonic.markNow()
            if (publish) show(EvidenceState.Live)
            continue
          }
          var event: Event = received
          var heard = false
          var last: Heard? = null
          var done: ItemBody? = null
          var shouldPublish = false
          var batchChars = 0
          var batchReplaced = false
          screenLock.withLock {
            val live = screen ?: LiveOutput()
            while (last == null) {
              when (val now = event) {
                is Event.Chunk -> {
                  val frames = framesOf(now.text, now.start, now.end)
                  if (!frames.isNullOrEmpty()) screen = live
                  frames?.forEach { frame ->
                    if (frame.kind == "replace") batchReplaced = true
                    batchChars += frame.text.length
                    live.apply(frame)
                  }
                  handle.caughtUp()
                  handle.ack()
                  heard = heard || !frames.isNullOrEmpty()
                  last = if (frames == null) Heard.Refused else if (frames.any { !it.running }) Heard.Finished else null
                }
                is Event.Ended -> last = if (now.end == StreamEnd.Lost) Heard.Lost else Heard.Refused
              }
              event = events.tryReceive().getOrNull() ?: break
            }
            if (last == Heard.Finished) {
              done = live.whole()
              screen = null
              pendingPublish = false
            } else if (heard || pendingPublish) {
              val elapsedMs = lastPublish?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
              if (elapsedMs >= LIVE_PUBLISH_MS) {
                windowChunks = 0
                windowChars = 0
              }
              if (batchReplaced) {
                windowChunks = 0
                windowChars = 0
              } else {
                windowChunks++
                windowChars += batchChars
              }
              val due = last != null || lastPublish == null || elapsedMs >= LIVE_PUBLISH_MS || (windowChunks <= 1 && windowChars < BURST_LIVE_CHARS)
              if (due) {
                if (live.changed()) {
                  host = live.shown()
                  shouldPublish = true
                }
                pendingPublish = false
                lastPublish = TimeSource.Monotonic.markNow()
              } else {
                pendingPublish = true
              }
            }
          }
          done?.let {
            host = it
            finished = it
            keepFinished()
            show(EvidenceState.Ready)
          }
          if (done == null && (shouldPublish || (heard && state.value.state != EvidenceState.Live && !pendingPublish))) show(EvidenceState.Live)
          last?.let { return it }
        }
      } catch (_: WireFault) {
        return Heard.Refused
      } finally {
        handle.cancel()
        events.close()
      }
    }

    private fun keepFinished() {
      val ref = settledAs ?: return
      remember(keyOf(thread, item, ref.revision), finished ?: return)
    }
  }

  private enum class Heard { Finished, Refused, Lost }

  private sealed interface Event {
    class Chunk(val text: String, val start: Int, val end: Int) : Event

    class Ended(val end: StreamEnd) : Event
  }

  private fun framesOf(text: String, start: Int, end: Int): List<CommandOutputFrame>? =
    try {
      val reader = JsonReader(text, start, end)
      reader.beginArray()
      val frames = ArrayList<CommandOutputFrame>(2)
      while (reader.nextElement()) frames += CommandOutputFrame.read(reader)
      frames
    } catch (_: WireFault) {
      null
    }

  private companion object {
    const val TAG = "orchestration.subscribeCommandOutput"
    const val PAUSED = -1
    const val ABILITIES_WAIT_MS = 10_000L
    const val LIVE_PUBLISH_MS = 24L
    const val BURST_LIVE_CHARS = 256
  }
}
