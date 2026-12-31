package dev.deepu.fast.core.handoff

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal interface HandoffHost {
  val ref: ThreadRef
  fun blocked(): String?
  fun targets(options: HandoffOptions): List<HandoffTarget>
  fun available(target: HandoffTarget, folder: HandoffFolder?): Boolean
  suspend fun <P, R> call(rpc: Rpc<P, R>, input: P, allowed: () -> Boolean): Outcome<R>
}

class HandoffController internal constructor(private val scope: CoroutineScope, private val host: HandoffHost) {
  private val current = MutableStateFlow<HandoffState>(HandoffState.Loading)
  val state = current.asStateFlow()
  private val thread = host.ref.threadId

  init {
    load()
  }

  fun refresh() {
    val shown = current.value
    if (shown !is HandoffState.Choosing && shown !is HandoffState.Cancelled && shown !is HandoffState.Failed) return
    if (current.compareAndSet(shown, HandoffState.Loading)) load((shown as? HandoffState.Failed)?.id)
  }

  fun move(environmentId: EnvironmentId, projectId: ProjectId?) {
    val shown = current.value as? HandoffState.Choosing ?: return
    val target = shown.targets.singleOrNull { it.environmentId == environmentId } ?: return
    if (environmentId == host.ref.environmentId || target.unavailable != null) return
    val folder = target.folders.singleOrNull { it.id == projectId }
    if (target.scratch && projectId != null || !target.scratch && folder == null) return
    val starting = HandoffState.Starting(target.label)
    if (!current.compareAndSet(shown, starting)) return
    scope.launch {
      fun eligible() = host.blocked() == null && host.available(target, folder)
      val result = if (!eligible()) {
        HandoffState.Failed(host.blocked() ?: "The destination changed. Check the available computers again.")
      } else {
        val move = StartMove(thread, environmentId, projectId)
        when (val reply = host.call(HandoffCodec.start, move, ::eligible)) {
          is Outcome.Ok -> if (reply.value.environmentId == environmentId) reply.value.state else unconfirmed()
          else -> reply.failure()
        }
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
    scope.launch {
      val reply = host.call(HandoffCodec.cancel, CancelMove(thread, id)) { true }
      current.value = if (reply is Outcome.Ok) HandoffState.Cancelled else reply.failure()
    }
  }

  private fun load(retrying: String? = null) = scope.launch {
    val existing = status()
    val retry = retrying != null && existing is HandoffState.Failed && existing.id == retrying
    val result = existing?.takeUnless { retry } ?: host.blocked()?.let { HandoffState.Failed(it) } ?: run {
      when (val reply = host.call(HandoffCodec.options, thread) { true }) {
        is Outcome.Ok -> HandoffState.Choosing(host.targets(reply.value))
        else -> reply.failure()
      }
    }
    publish(HandoffState.Loading, result)
  }

  private suspend fun status(): HandoffState? {
    val reply = host.call(HandoffCodec.status, thread) { true }
    if (reply !is Outcome.Ok) return reply.failure()
    val source = reply.value
    return when {
      source.id != thread || source.transfer?.environmentId == host.ref.environmentId -> unconfirmed()
      source.transfer != null -> source.transfer.state
      source.fenced -> HandoffState.Failed("Take ownership on this computer before moving this thread.")
      else -> null
    }
  }

  private suspend fun publish(previous: HandoffState, next: HandoffState) {
    var before = previous
    var after = next
    var interval = 1_000L
    while (current.compareAndSet(before, after)) {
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
    Outcome.NotPermitted -> HandoffState.Failed("Check your access and make sure the thread is still idle.")
    Outcome.Offline -> HandoffState.Failed("Reconnect to the source computer and try again.")
    else -> unconfirmed()
  }
}
