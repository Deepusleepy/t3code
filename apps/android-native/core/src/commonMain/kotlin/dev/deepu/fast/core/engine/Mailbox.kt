package dev.deepu.fast.core.engine

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one way anything reaches an owner. Any thread may send; exactly one thread at a time runs the
 * owner's turn, so everything the owner holds needs no lock. Handling never suspends: work that
 * waits (a timer, a read, the network) runs elsewhere and comes back as a message. Whatever handling
 * one message throws, an [Error] included, is reported and answers that message; the turn goes on.
 * Once the scope is cancelled no further message is handled, not even the rest of the turn.
 *
 * [post] leaves the turn to the pool of [scope], which is what a caller on the main thread needs.
 * [deliverOffMain] is for a worker thread that already holds the message's data, as the socket reader does
 * with a token: when the owner is idle it handles that one message where it stands, which saves the
 * wake of a parked pool thread, and leaves whatever else is waiting to the pool.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
internal abstract class Mailbox<M : Any>(private val scope: CoroutineScope, private val onError: (Throwable) -> Unit) {
  private class Node<M>(val message: M) {
    var next: Node<M>? = null
  }

  private val inbox = AtomicReference<Node<M>?>(null)
  private val unseen = AtomicInt(0)
  private val job = scope.coroutineContext[Job]
  private var taken: Node<M>? = null
  private var stopping = false

  init {
    job?.invokeOnCompletion {
      unseen.store(CLOSED)
      strand(inbox.exchange(null))
    }
  }

  /** False once the owner has stopped. The message then went to [undelivered]. */
  fun post(message: M): Boolean {
    when (enqueue(message)) {
      Queued.Closed -> return false
      Queued.Idle -> handOff(1)
      Queued.Busy -> Unit
    }
    return true
  }

  /** As [post], but an idle owner handles the message on the calling thread, which must not be the main thread. */
  fun deliverOffMain(message: M): Boolean {
    when (enqueue(message)) {
      Queued.Closed -> return false
      Queued.Idle -> turn(inPlace = true, owed = 1)
      Queued.Busy -> Unit
    }
    return true
  }

  protected abstract fun handle(message: M)

  /** Runs after the messages of one turn, on the thread that handled them. [inPlace]: that thread is the one that called [deliverOffMain]. */
  protected open fun turnEnded(inPlace: Boolean) = Unit

  /** [message] will never be handled: the owner stopped first, or handling it threw [cause]. Whoever waits on it is answered here, on any thread. */
  protected open fun undelivered(message: M, cause: Throwable?) = Unit

  /** Ends the owner after the message being handled. Only a turn may call it. */
  fun stop() {
    stopping = true
  }

  private enum class Queued { Idle, Busy, Closed }

  private fun enqueue(message: M): Queued {
    if (unseen.load() < 0) {
      answer(message, null)
      return Queued.Closed
    }
    val node = Node(message)
    while (true) {
      val head = inbox.load()
      node.next = head
      if (inbox.compareAndSet(head, node)) break
    }
    val before = unseen.fetchAndIncrement()
    if (before < 0) {
      strand(inbox.exchange(null))
      return Queued.Closed
    }
    return if (before == 0) Queued.Idle else Queued.Busy
  }

  private fun turn(inPlace: Boolean, owed: Int) {
    var missed = owed
    var remaining = if (inPlace) 1 else MAX_TURN
    while (true) {
      if (unseen.load() < 0) {
        close()
        return
      }
      var handled = 0
      while (handled < remaining && !stopping && isScopeActive()) {
        val message = next() ?: break
        handled++
        try {
          handle(message)
        } catch (failure: Throwable) {
          onError(failure)
          answer(message, failure)
        }
      }
      remaining -= handled
      if (handled > 0) {
        try {
          turnEnded(inPlace)
        } catch (failure: Throwable) {
          onError(failure)
        }
      }
      if (stopping || !isScopeActive()) {
        unseen.store(CLOSED)
        close()
        return
      }
      if (taken == null && inbox.load() == null) {
        missed = unseen.addAndFetch(-missed)
        if (missed < 0) {
          close()
          return
        }
        if (missed == 0) return
      }
      if (inPlace || remaining == 0) {
        handOff(missed)
        return
      }
    }
  }

  /** A turn is owed to whatever was queued, so it starts even when the scope is already ending and then finds the mailbox closed. */
  private fun handOff(owed: Int) {
    scope.launch(start = CoroutineStart.ATOMIC) { turn(inPlace = false, owed = owed) }
  }

  private fun next(): M? {
    var node = taken
    if (node == null) {
      var oldestFirst = inbox.exchange(null) ?: return null
      var rest = oldestFirst.next
      oldestFirst.next = null
      while (rest != null) {
        val older = rest.next
        rest.next = oldestFirst
        oldestFirst = rest
        rest = older
      }
      node = oldestFirst
    }
    taken = node.next
    return node.message
  }

  private fun close() {
    strand(taken)
    taken = null
    strand(inbox.exchange(null))
  }

  private fun strand(first: Node<M>?) {
    var node = first
    while (node != null) {
      answer(node.message, null)
      node = node.next
    }
  }

  private fun answer(message: M, cause: Throwable?) {
    try {
      undelivered(message, cause)
    } catch (failure: Throwable) {
      onError(failure)
    }
  }

  private fun isScopeActive(): Boolean = job?.isActive != false

  private companion object {
    const val MAX_TURN = 64
    const val CLOSED = Int.MIN_VALUE / 2
  }
}
