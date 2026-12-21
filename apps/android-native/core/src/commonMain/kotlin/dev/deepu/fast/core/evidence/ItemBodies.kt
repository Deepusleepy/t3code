package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class EvidenceState {
  /** The host is being asked. A body, if any, is what the phone already held. */
  Loading,
  Ready,

  /** Output is arriving as the command runs. */
  Live,

  /** No session came; nothing was asked. */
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

  /** The entry as the transcript shows it now. Asks again only when its revision changed, or a running call's arguments did. */
  fun follow(ref: EvidenceRef)

  fun retry()

  /** Idempotent. Stops any fetch or stream. */
  fun close()
}

/**
 * One host's item bodies, asked for only when a row opens. Settled bodies are kept by revision within
 * [maxChars], newest use first, so reopening a row shows its body at once. A running command's output
 * streams while it runs when the host offers it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ItemBodies(
  private val port: HostPort,
  parent: CoroutineScope,
  work: CoroutineDispatcher,
  private val streams: () -> Boolean,
  private val maxChars: Int = 2_000_000,
  private val maxEntries: Int = 64,
) {
  private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + work)
  private val cache = AtomicReference(LinkedHashMap<String, ItemBody>())

  fun open(thread: ThreadId, item: ItemId, ref: EvidenceRef): EvidenceHandle = Opened(thread, item, ref)

  private fun keyOf(thread: ThreadId, item: ItemId, ref: EvidenceRef) = "${thread.value}\u0000${item.value}\u0000${ref.revision}"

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

  private inner class Opened(private val thread: ThreadId, private val item: ItemId, private var ref: EvidenceRef) : EvidenceHandle {
    private val generation = AtomicInt(0)
    private var job: Job? = null
    private val state = MutableStateFlow(EvidenceModel(null, EvidenceState.Loading))
    override val model: StateFlow<EvidenceModel> = state.asStateFlow()

    init {
      load(ref, keep = null)
    }

    override fun follow(ref: EvidenceRef) {
      if (generation.load() < 0) return
      val prior = this.ref
      this.ref = ref
      if (prior.revision != ref.revision || prior.fetches != ref.fetches) load(ref, keep = state.value.body)
      else if (ref.running && prior.local != ref.local) load(ref, keep = null)
    }

    override fun retry() {
      if (generation.load() < 0) return
      val now = state.value.state
      if (now == EvidenceState.Loading || now == EvidenceState.Live) return
      load(ref, keep = state.value.body)
    }

    override fun close() {
      generation.store(Int.MIN_VALUE)
      job?.cancel()
      job = null
    }

    private fun load(ref: EvidenceRef, keep: ItemBody?) {
      job?.cancel()
      val gen = generation.incrementAndFetch()
      val local = keep ?: if (ref.local != null) ItemBodyReader.localInput(ref.local) else null
      if (!ref.fetches) {
        state.value = EvidenceModel(local ?: ItemBody.Empty, EvidenceState.Ready)
        return
      }
      val key = keyOf(thread, item, ref)
      if (!ref.running) {
        cached(key)?.let {
          state.value = EvidenceModel(it, EvidenceState.Ready)
          return
        }
      }
      state.value = EvidenceModel(local, EvidenceState.Loading)
      job =
        scope.launch {
          if (ref.running && ref.kind == EvidenceKind.Command && streams()) live(gen, ref, key) else fetch(gen, ref, key)
        }
    }

    private fun publish(gen: Int, model: EvidenceModel) = state.update { if (generation.load() == gen) model else it }

    private fun failed(gen: Int, state: EvidenceState, message: String? = null) =
      this.state.update { if (generation.load() == gen) EvidenceModel(it.body, state, message) else it }

    private suspend fun fetch(gen: Int, ref: EvidenceRef, key: String) {
      when (val outcome = port.call(PlainRpcs.getTurnItem, TurnItemQuery(thread, item, ref.revision))) {
        is Outcome.Ok -> {
          val raw = outcome.value.item ?: return failed(gen, EvidenceState.Gone)
          val body = ItemBodyReader.read(raw) ?: return failed(gen, EvidenceState.Failed)
          if (!ref.running) remember(key, body)
          publish(gen, EvidenceModel(body, EvidenceState.Ready))
        }
        Outcome.Offline -> failed(gen, EvidenceState.Offline)
        Outcome.NotPermitted -> failed(gen, EvidenceState.NotPermitted)
        is Outcome.Refused -> failed(gen, EvidenceState.Failed, outcome.message)
        Outcome.Unconfirmed, is Outcome.Unreadable -> failed(gen, EvidenceState.Failed)
      }
    }

    private suspend fun live(gen: Int, ref: EvidenceRef, key: String) {
      val terminal = TerminalText(MAX_LIVE_CHARS)
      var truncated = false
      var session: SessionPort? = null
      repeat(MAX_STREAM_TRIES) {
        val next = nextSession(session) ?: return failed(gen, EvidenceState.Offline)
        session = next
        val events = Channel<Event>(Channel.UNLIMITED)
        val sink =
          object : StreamSink {
            override fun chunk(text: String, start: Int, end: Int) {
              events.trySend(Event.Chunk(text.substring(start, end)))
            }

            override fun ended(end: StreamEnd) {
              events.trySend(Event.Ended(end))
            }
          }
        val payload = StringBuilder(96).also { CommandOutputQuery(thread, item).write(it) }.toString()
        val handle = next.subscribe(TAG, payload, sink)
        try {
          for (event in events) {
            when (event) {
              is Event.Chunk -> {
                var running = true
                val frames = framesOf(event.values) ?: return failed(gen, EvidenceState.Failed)
                for (frame in frames) {
                  if (frame.kind == "replace") terminal.clear()
                  terminal.append(frame.text)
                  truncated = if (frame.kind == "replace") frame.truncated else truncated || frame.truncated
                  running = frame.running
                }
                if (frames.isNotEmpty()) publish(gen, EvidenceModel(liveBody(terminal, truncated), if (running) EvidenceState.Live else EvidenceState.Ready))
                handle.ack()
                if (!running) return
              }
              is Event.Ended ->
                when (event.end) {
                  StreamEnd.Lost -> break
                  else -> return fetch(gen, ref, key)
                }
            }
          }
        } finally {
          handle.cancel()
          events.close()
        }
      }
      failed(gen, EvidenceState.Offline)
    }

    private suspend fun nextSession(after: SessionPort?): SessionPort? =
      withTimeoutOrNull(SESSION_WAIT_MS) { port.sessions.first { it != null && it !== after && !it.ended.isCompleted } }
  }

  private sealed interface Event {
    class Chunk(val values: String) : Event

    class Ended(val end: StreamEnd) : Event
  }

  private fun liveBody(terminal: TerminalText, truncated: Boolean): ItemBody {
    val text = terminal.text()
    if (text.isEmpty()) return ItemBody.Empty
    return ItemBody(listOf(BodySection(SectionKind.Output, TextLines.of(text), if (truncated || terminal.dropped) Cut.Earlier else Cut.None)))
  }

  private fun framesOf(values: String): List<CommandOutputFrame>? =
    try {
      val reader = JsonReader(values)
      reader.beginArray()
      val frames = ArrayList<CommandOutputFrame>(2)
      while (reader.nextElement()) frames += CommandOutputFrame.read(reader)
      frames
    } catch (_: WireFault) {
      null
    }

  private companion object {
    const val TAG = "orchestration.subscribeCommandOutput"
    const val MAX_LIVE_CHARS = 256 * 1024
    const val MAX_STREAM_TRIES = 3
    const val SESSION_WAIT_MS = 10_000L
  }
}
