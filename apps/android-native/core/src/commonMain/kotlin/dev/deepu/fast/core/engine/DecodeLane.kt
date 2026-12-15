package dev.deepu.fast.core.engine

import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.wire.WireFault
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Where one attempt's decoded work goes. Calls arrive in wire order, from one thread at a time. */
internal interface LaneOutput<V> {
  /** [chars] is what the values weighed on the wire. The receiver hands it back with [DecodeLane.applied]. */
  fun decoded(values: List<V>, chars: Int)

  fun undecodable(detail: String, form: OptIn?)

  fun overflow(pendingChars: Long)

  fun ended(end: StreamEnd)
}

/**
 * Decodes one attempt's chunks in order, away from its owner. A large chunk is decoded on the decode
 * pool so the router never waits behind it; a small one is decoded where it arrives whenever nothing
 * is queued ahead of it, which saves a live token one thread hop. The host gets credit for the next
 * chunk only while the decoded work the owner has not applied yet fits the soft budget, and an attempt
 * that still outgrows the hard budget is reported and stopped, never trimmed.
 */
@kotlin.OptIn(ExperimentalAtomicApi::class)
internal class DecodeLane<V>(
  private val decoder: ChunkDecoder<V>,
  private val scope: CoroutineScope,
  private val out: LaneOutput<V>,
  private val softChars: Long,
  private val hardChars: Long,
  private val inlineChars: Int = INLINE_CHARS,
) : StreamSink {
  private sealed interface Work

  private class Chunk(val text: String, val start: Int, val end: Int) : Work

  private class End(val end: StreamEnd) : Work

  private sealed interface Lane {
    data object Idle : Lane

    class Running(val queue: Channel<Work>, val worker: Job) : Lane

    data object Closed : Lane
  }

  private val lane = AtomicReference<Lane>(Lane.Idle)
  private val queued = AtomicInt(0)
  private val pending = AtomicLong(0)
  private val owed = AtomicInt(0)

  @Volatile private var handle: StreamHandle? = null
  @Volatile private var stopped = false

  /** The handle arrives after the subscribe returns, which may be after the first chunk. */
  fun bind(handle: StreamHandle) {
    this.handle = handle
    release()
  }

  override fun chunk(text: String, start: Int, end: Int) {
    if (stopped) return
    val size = end - start
    val waiting = pending.addAndFetch(size.toLong())
    if (waiting > hardChars) {
      stopped = true
      out.overflow(waiting)
      return
    }
    if (waiting <= softChars) {
      grant()
    } else {
      owed.incrementAndFetch()
      if (pending.load() <= softChars) release()
    }
    if (size <= inlineChars && queued.load() == 0) {
      decode(text, start, end)
    } else {
      enqueue(Chunk(text, start, end))
    }
  }

  override fun ended(end: StreamEnd) {
    if (queued.load() == 0) {
      finish(end)
    } else {
      enqueue(End(end))
    }
  }

  /** The owner applied [chars] of decoded work. Credit withheld for it goes out now. */
  fun applied(chars: Int) {
    pending.addAndFetch(-chars.toLong())
    release()
  }

  /** Stops decoding and delivering. The attempt's handle is cancelled by whoever replaces the attempt. */
  fun close() {
    stopped = true
    val prior = lane.exchange(Lane.Closed)
    if (prior is Lane.Running) {
      prior.queue.close()
      prior.worker.cancel()
    }
  }

  private fun enqueue(work: Work) {
    val target = startLane() ?: return
    queued.incrementAndFetch()
    if (target.queue.trySend(work).isFailure) queued.fetchAndDecrement()
  }

  private fun startLane(): Lane.Running? {
    while (true) {
      when (val current = lane.load()) {
        is Lane.Running -> return current
        Lane.Closed -> return null
        Lane.Idle -> {
          val queue = Channel<Work>(Channel.UNLIMITED)
          val worker =
            scope.launch(start = CoroutineStart.LAZY) {
              for (work in queue) {
                when (work) {
                  is Chunk -> decode(work.text, work.start, work.end)
                  is End -> finish(work.end)
                }
                queued.fetchAndDecrement()
              }
            }
          val created = Lane.Running(queue, worker)
          if (lane.compareAndSet(Lane.Idle, created)) {
            worker.start()
            return created
          }
          queue.close()
          worker.cancel()
        }
      }
    }
  }

  private fun decode(text: String, start: Int, end: Int) {
    if (stopped) return
    val values = ArrayList<V>(2)
    try {
      decoder.decode(text, start, end, values)
    } catch (fault: RuntimeException) {
      stopped = true
      out.undecodable(fault.message ?: "unreadable chunk", (fault as? WireFault)?.form)
      return
    }
    out.decoded(values, end - start)
  }

  private fun finish(end: StreamEnd) {
    if (stopped) return
    stopped = true
    out.ended(end)
  }

  private fun grant() {
    val handle = handle
    if (handle == null) owed.incrementAndFetch() else handle.ack()
  }

  private fun release() {
    val handle = handle ?: return
    while (pending.load() <= softChars) {
      val waiting = owed.load()
      if (waiting == 0) return
      if (owed.compareAndSet(waiting, waiting - 1)) handle.ack()
    }
  }

  companion object {
    const val INLINE_CHARS = 2 * 1024
  }
}
