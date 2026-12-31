package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

class LiveConversation internal constructor(private val core: Registry, private val ref: ThreadRef, private val identity: SessionIdentity) {
  private val engine = core.engines.find { it.owner.env == ref.environmentId }
  private val session = core.port(ref.environmentId)?.sessions?.value

  private fun state() = engine?.threadView(ref.threadId)?.value?.takeIf {
    it.confirmedSession === identity && engine.grantLease.isCurrent && engine.mayRead(ref.threadId) &&
      session != null && core.port(ref.environmentId)?.sessions?.value === session && !session.ended.isCompleted
  }?.state

  fun pendingSecret(): SecretRequest? {
    val thread = state() ?: return null
    thread.timeline.forEachRef { item ->
      if (item.isLocal && item.source == ref.threadId) {
        val request = (thread.item(item) as? TurnItem.SecretRequest)?.request
        if (request != null && request.answerable && request.threadId == ref.threadId && request.itemId == item.item) return request
      }
    }
    return null
  }

  fun stopTarget(key: String): StopTarget.Agent? {
    val thread = state() ?: return null
    val item = thread.items[key] as? TurnItem.Subagent ?: return null
    val child = item.childThreadId?.takeIf { item.origin == "app_owned" && it != ref.threadId }
    if (item.header.runId == null && child == null) return null
    return StopTarget.Agent(ref.threadId, item.subagentId, item.header.runId, child)
  }

  suspend fun send(call: ConversationCall): Boolean = try {
    check(state() != null)
    checkNotNull(session).call(call.method, call.payload, JsonReader::readRaw)
    true
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    false
  }

  suspend fun stop(target: StopTarget.Agent, id: String) = coroutineScope {
    target.stop(id).map { call -> async { send(call) } }.awaitAll().all { it }
  }
}

fun T3Core.conversation(ref: ThreadRef, identity: SessionIdentity) = LiveConversation(runtime as Registry, ref, identity)
