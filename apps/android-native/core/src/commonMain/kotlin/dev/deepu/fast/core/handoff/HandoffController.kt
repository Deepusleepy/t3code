package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal interface HandoffHost {
  val ref: ThreadRef
  fun blocked(): String?
  fun requestId(): String? = null
  fun targets(options: List<HandoffOption>): List<HandoffTarget>
  fun available(target: HandoffTarget, folder: HandoffFolder): Boolean
  suspend fun adopt(destination: ThreadRef): Outcome<Unit>
  suspend fun <P, R> call(rpc: Rpc<P, R>, input: P, allowed: () -> Boolean): Outcome<R>
}

class HandoffController internal constructor(private val scope: CoroutineScope, private val host: HandoffHost) {
  private val current = MutableStateFlow<HandoffState>(HandoffState.Loading)
  val state = current.asStateFlow()
  private val thread = host.ref.threadId
  private var polling: Job? = null
  private var requestedMove: Pair<String, EnvironmentId>? = null

  init {
    load()
  }

  fun refresh() {
    val shown = current.value
    when (shown) {
      is HandoffState.Choosing, HandoffState.Cancelled, is HandoffState.Failed,
      is HandoffState.Pending, is HandoffState.Departing -> Unit
      else -> return
    }
    if (!current.compareAndSet(shown, HandoffState.Loading)) return
    polling?.cancel()
    load((shown as? HandoffState.Failed)?.id)
  }

  fun adopt() {
    val shown = current.value as? HandoffState.AwaitingAdoption ?: return
    if (!current.compareAndSet(shown, HandoffState.Adopting)) return
    scope.launch {
      when (val reply = host.adopt(host.ref)) {
        is Outcome.Ok -> {
          current.value = HandoffState.Loading
          load()
        }
        else -> current.value = HandoffState.AwaitingAdoption(
          (reply as? Outcome.Refused)?.message ?: "Couldn’t take ownership. Check your connection and access.",
        )
      }
    }
  }

  fun move(environmentId: EnvironmentId, projectId: ProjectId?) {
    val shown = current.value as? HandoffState.Choosing ?: return
    val target = shown.targets.singleOrNull { it.environmentId == environmentId } ?: return
    if (environmentId == host.ref.environmentId || target.unavailable != null) return
    val folder = target.folders.singleOrNull { it.id == projectId }
    if (target.scratch) {
      if (projectId != null) return
    } else if (folder == null) return
    val starting = HandoffState.Starting(target.label)
    if (!current.compareAndSet(shown, starting)) return
    scope.launch {
      fun eligible() = host.blocked() == null && (folder == null || host.available(target, folder)) &&
        (shown.requestId == null || host.requestId() == shown.requestId)
      val result = if (!eligible()) {
        HandoffState.Failed(host.blocked() ?: "The destination changed. Check the available computers again.")
      } else {
        val move = StartMove(thread, environmentId, projectId, shown.requestId)
        val reply = host.call(HandoffCodec.start, move, ::eligible)
        val started = (reply as? Outcome.Ok)?.value?.takeIf { it.environmentId == environmentId }?.state
        requestedMove = (started as? HandoffState.Move)?.let { it.id to environmentId }
        started ?: status() ?: reply.failure()
      }
      publish(starting, result)
    }
  }

  fun cancel() {
    val shown = current.value
    val id = when (shown) {
      is HandoffState.Pending -> shown.id
      is HandoffState.Failed -> shown.id ?: return
      else -> return
    }
    if (!current.compareAndSet(shown, HandoffState.Cancelling)) return
    polling?.cancel()
    scope.launch {
      val reply = host.call(HandoffCodec.cancel, CancelMove(thread, id)) { true }
      val result = if (reply is Outcome.Ok) HandoffState.Cancelled else status(id) ?: HandoffState.Cancelled
      publish(HandoffState.Cancelling, result)
    }
  }

  private fun load(retrying: String? = null) = scope.launch {
    val existing = status()
    val retry = retrying != null && existing is HandoffState.Failed && existing.id == retrying
    val result = existing?.takeUnless { retry } ?: host.blocked()?.let { HandoffState.Failed(it) } ?: run {
      when (val reply = host.call(HandoffCodec.options, thread) { true }) {
        is Outcome.Ok -> {
          val request = host.requestId()?.let { MoveRequest(thread, it) }
          val pending = request?.takeIf {
            (host.call(HandoffCodec.request, it) { true } as? Outcome.Ok)?.value == it
          }
          HandoffState.Choosing(host.targets(reply.value), pending?.itemId)
        }
        else -> reply.failure()
      }
    }
    publish(HandoffState.Loading, result)
  }

  private suspend fun status(fallbackId: String? = null): HandoffState? {
    val reply = host.call(HandoffCodec.status, thread) { true }
    if (reply !is Outcome.Ok) return reply.failure().copy(id = fallbackId)
    val source = reply.value
    return when {
      source.id != thread || source.transfer?.environmentId == host.ref.environmentId -> unconfirmed().copy(id = fallbackId)
      source.transfer != null -> source.transfer.state
      source.fenced && thread.value.startsWith("thread:import:") -> HandoffState.AwaitingAdoption()
      source.fenced -> HandoffState.Failed("This thread belongs to a limited link and can’t be moved.")
      else -> null
    }
  }

  private suspend fun publish(previous: HandoffState, next: HandoffState) {
    if (next is HandoffState.Pending || next is HandoffState.Departing) polling = currentCoroutineContext().job
    var before = previous
    var after = next
    var interval = 1_000L
    while (current.compareAndSet(before, after)) {
      if (after is HandoffState.Moved && requestedMove == (after.id to after.destination.environmentId)) host.adopt(after.destination)
      if (after !is HandoffState.Pending && after !is HandoffState.Departing) return
      delay(interval)
      if (current.value != after) return
      before = after
      after = status() ?: if (before is HandoffState.Pending) HandoffState.Cancelled else unconfirmed()
      interval = (interval * 2).coerceAtMost(8_000L)
    }
  }

  private fun unconfirmed() = HandoffState.Failed("Couldn’t confirm the move. Check its status before trying again.")

  private fun Outcome<*>.failure() = when (this) {
    is Outcome.Refused -> HandoffState.Failed(
      if (tag == "Unsupported") "Update this computer to move threads."
      else message?.takeIf { it.isNotBlank() } ?: "The computer refused the move.",
    )
    Outcome.NotPermitted -> HandoffState.Failed("Check your access and refresh the thread.")
    Outcome.Offline -> HandoffState.Failed("Reconnect to the source computer and try again.")
    else -> unconfirmed()
  }
}
