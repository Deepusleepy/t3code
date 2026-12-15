package dev.deepu.fast.core.commands

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.textOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

enum class OutboxState { Queued, Sending, Uncertain, Accepted, Failed }

data class OutboxEntry(
  val commandId: String,
  val threadId: ThreadId,
  val kind: String,
  val messageId: String?,
  val payload: JsonObject,
  val state: OutboxState,
  val createdAtMs: Long,
  val attempts: Int,
) {
  val text: String?
    get() = payload.string("text")

  val requestId: String?
    get() = payload.string("requestId")
}

/**
 * Commands persist with their exact payload before the first send. A reply lost with the socket
 * leaves the command uncertain; it is resent with the identical payload (same commandId, new
 * request id) on the next session, at most twice, and the server's receipt dedupes it. A send stays
 * optimistic until its messageId shows up in the thread's projection.
 */
class Outbox(
  private val environmentId: EnvironmentId,
  private val db: Database,
  private val scope: CoroutineScope,
  private val sessions: StateFlow<RpcSession?>,
  private val nowMs: () -> Long,
) {
  private val _entries = MutableStateFlow<List<OutboxEntry>>(emptyList())
  val entries: StateFlow<List<OutboxEntry>> = _entries.asStateFlow()
  private val sendLock = Mutex()

  companion object {
    const val MAX_SENDS = 3
    const val CONFIRMATION_MS = 60_000L
  }

  fun start() {
    scope.launch(db.writer) {
      val loaded =
        db.readOnWriter {
          query("SELECT command_id, thread, kind, message_id, payload, state, created_at, attempts FROM outbox WHERE env = ? ORDER BY created_at", environmentId.value) {
            OutboxEntry(
              commandId = it.getText(0),
              threadId = ThreadId(it.getText(1)),
              kind = it.getText(2),
              messageId = it.textOrNull(3),
              payload = WireJson.parseToJsonElement(it.getText(4)) as JsonObject,
              state = OutboxState.valueOf(it.getText(5)).let { state -> if (state == OutboxState.Sending) OutboxState.Uncertain else state },
              createdAtMs = it.getLong(6),
              attempts = it.getLong(7).toInt(),
            )
          }
        }
      _entries.value = loaded
      sessions.filterNotNull().collect { drain(it) }
    }
  }

  fun submit(entry: OutboxEntry) {
    scope.launch(db.writer) {
      persist(entry)
      _entries.value = _entries.value + entry
      sessions.value?.let { drain(it) }
    }
  }

  /** Queues a failed send again with the same command and message ids. */
  suspend fun retry(messageId: String) =
    withContext(db.writer) {
      val entry = _entries.value.firstOrNull { it.messageId == messageId && it.state == OutboxState.Failed } ?: return@withContext
      update(entry.copy(state = OutboxState.Queued, attempts = 0, createdAtMs = nowMs()))
      sessions.value?.let { session -> scope.launch { drain(session) } }
    }

  suspend fun discard(messageId: String) =
    withContext(db.writer) {
      val entry = _entries.value.firstOrNull { it.messageId == messageId && it.state == OutboxState.Failed } ?: return@withContext
      remove(entry.commandId)
    }

  /** Drops sends whose message the thread already shows, and fails ones unconfirmed for too long. */
  suspend fun reconcile(threadId: ThreadId, isSeen: (String) -> Boolean) =
    withContext(db.writer) {
      val now = nowMs()
      for (entry in _entries.value) {
        if (entry.threadId != threadId || entry.kind != "message.dispatch") continue
        val messageId = entry.messageId ?: continue
        when {
          isSeen(messageId) -> remove(entry.commandId)
          entry.state != OutboxState.Failed && entry.state != OutboxState.Accepted && now - entry.createdAtMs > CONFIRMATION_MS ->
            update(entry.copy(state = OutboxState.Failed))
        }
      }
    }

  private suspend fun drain(session: RpcSession) =
    sendLock.withLock {
      for (entry in _entries.value) {
        if (entry.state != OutboxState.Queued && entry.state != OutboxState.Uncertain) continue
        if (!session.isOpen) return@withLock
        send(session, entry)
      }
    }

  private suspend fun send(session: RpcSession, entry: OutboxEntry) {
    if (entry.attempts >= MAX_SENDS) {
      update(entry.copy(state = OutboxState.Failed))
      return
    }
    val sending = entry.copy(state = OutboxState.Sending, attempts = entry.attempts + 1)
    update(sending)
    try {
      session.call(DISPATCH_COMMAND, entry.payload)
      if (entry.kind == "message.dispatch") update(sending.copy(state = OutboxState.Accepted)) else remove(entry.commandId)
    } catch (lost: ConnectionLost) {
      update(sending.copy(state = if (sending.attempts >= MAX_SENDS) OutboxState.Failed else OutboxState.Uncertain))
    } catch (failed: RpcFailed) {
      if (entry.kind == "message.dispatch") update(sending.copy(state = OutboxState.Failed)) else remove(entry.commandId)
    }
  }

  private suspend fun update(entry: OutboxEntry) =
    withContext(db.writer) {
      persist(entry)
      _entries.value = _entries.value.map { if (it.commandId == entry.commandId) entry else it }
    }

  private suspend fun remove(commandId: String) =
    withContext(db.writer) {
      db.writeBlocking { execute("DELETE FROM outbox WHERE command_id = ?", commandId) }
      _entries.value = _entries.value.filterNot { it.commandId == commandId }
    }

  private fun persist(entry: OutboxEntry) {
    db.writeBlocking {
      execute(
        "INSERT OR REPLACE INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        entry.commandId, environmentId.value, entry.threadId.value, entry.kind, entry.messageId, entry.payload.toString(), entry.state.name, entry.createdAtMs, entry.attempts,
      )
    }
  }
}
