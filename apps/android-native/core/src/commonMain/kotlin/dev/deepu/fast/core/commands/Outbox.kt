package dev.deepu.fast.core.commands

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.ConnectionLost
import dev.deepu.fast.core.net.ReplyTimeout
import dev.deepu.fast.core.net.RpcFailed
import dev.deepu.fast.core.net.RpcSession
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.store.Database
import dev.deepu.fast.core.store.longOrNull
import dev.deepu.fast.core.store.textOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

enum class OutboxState { Queued, Sending, Uncertain, Accepted, Failed, Delivered }

data class OutboxEntry(
  val commandId: String,
  val threadId: ThreadId,
  val kind: String,
  val messageId: String?,
  val payload: JsonObject,
  val state: OutboxState,
  val createdAtMs: Long,
  val attempts: Int,
  val firstSentAtMs: Long? = null,
) {
  val text: String?
    get() = payload.string("text")

  val requestId: String?
    get() = payload.string("requestId")
}

/**
 * Durable commands persist with their exact payload before the first send. A reply lost with the
 * socket leaves the command uncertain; it is resent with the identical payload (same commandId, new
 * request id) on the next session, at most [MAX_SENDS] times, and the server's receipt dedupes it.
 *
 * Entry state has one writer, the environment's writer dispatcher. A send result applies only to
 * the attempt that is still current, so an echo or a discard that landed while the request was out
 * always wins. Seeing a message in the thread is terminal: the durable row goes and the entry stays
 * in memory as [OutboxState.Delivered] until the thread renders the server's row for it.
 */
class Outbox(
  private val environmentId: EnvironmentId,
  private val db: Database,
  private val scope: CoroutineScope,
  private val sessions: StateFlow<RpcSession?>,
  private val wallClockMs: () -> Long,
) {
  private val _entries = MutableStateFlow<List<OutboxEntry>>(emptyList())
  val entries: StateFlow<List<OutboxEntry>> = _entries.asStateFlow()
  private val sendLock = Mutex()
  private var job: Job? = null

  companion object {
    const val MAX_SENDS = 3
    const val CONFIRMATION_MS = 60_000L
  }

  fun start() {
    if (job != null) return
    job =
      scope.launch(db.writer) {
        val loaded =
          db.readOnWriter {
            query(
              "SELECT command_id, thread, kind, message_id, payload, state, created_at, attempts, first_sent_at FROM outbox WHERE env = ? ORDER BY created_at",
              environmentId.value,
            ) {
              val stored = OutboxState.entries.firstOrNull { state -> state.name == it.getText(5) } ?: OutboxState.Uncertain
              OutboxEntry(
                commandId = it.getText(0),
                threadId = ThreadId(it.getText(1)),
                kind = it.getText(2),
                messageId = it.textOrNull(3),
                payload = WireJson.parseToJsonElement(it.getText(4)) as JsonObject,
                state = if (stored == OutboxState.Sending) OutboxState.Uncertain else stored,
                createdAtMs = it.getLong(6),
                attempts = it.getLong(7).toInt(),
                firstSentAtMs = it.longOrNull(8),
              )
            }
          }
        _entries.value = loaded + _entries.value.filter { pending -> loaded.none { it.commandId == pending.commandId } }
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
      replace(entry.copy(state = OutboxState.Queued, attempts = 0, firstSentAtMs = null))
      sessions.value?.let { session -> scope.launch(db.writer) { drain(session) } }
    }

  suspend fun discard(messageId: String) =
    withContext(db.writer) {
      val entry = _entries.value.firstOrNull { it.messageId == messageId && it.state == OutboxState.Failed } ?: return@withContext
      remove(entry.commandId)
    }

  /**
   * Called on the writer after each derived batch. `isSeen` says the server has the message;
   * `isRendered` says the thread shows the server's row for it, so the optimistic one can go.
   */
  fun reconcile(threadId: ThreadId, isSeen: (String) -> Boolean, isRendered: (String) -> Boolean) {
    val now = wallClockMs()
    for (entry in _entries.value) {
      if (entry.threadId != threadId || entry.kind != DISPATCH_KIND) continue
      val messageId = entry.messageId ?: continue
      when {
        entry.state == OutboxState.Delivered -> if (isRendered(messageId)) forget(entry.commandId)
        isSeen(messageId) -> {
          deleteRow(entry.commandId)
          if (isRendered(messageId)) forget(entry.commandId) else setInMemory(entry.copy(state = OutboxState.Delivered))
        }
        entry.state in awaitingConfirmation && entry.firstSentAtMs != null && now - entry.firstSentAtMs > CONFIRMATION_MS ->
          replace(entry.copy(state = OutboxState.Failed))
      }
    }
  }

  private suspend fun drain(session: RpcSession) =
    sendLock.withLock {
      for (snapshot in _entries.value) {
        if (!session.isOpen) return@withLock
        val entry = current(snapshot.commandId) ?: continue
        if (entry.state != OutboxState.Queued && entry.state != OutboxState.Uncertain) continue
        send(session, entry)
      }
    }

  private suspend fun send(session: RpcSession, entry: OutboxEntry) {
    if (entry.attempts >= MAX_SENDS) {
      replace(entry.copy(state = OutboxState.Failed))
      return
    }
    val attempt = entry.attempts + 1
    val sending = entry.copy(state = OutboxState.Sending, attempts = attempt, firstSentAtMs = entry.firstSentAtMs ?: wallClockMs())
    replace(sending)
    val outcome =
      try {
        session.call(DISPATCH_COMMAND, entry.payload)
        Outcome.Accepted
      } catch (lost: ConnectionLost) {
        Outcome.Unknown
      } catch (timeout: ReplyTimeout) {
        Outcome.Unknown
      } catch (failed: RpcFailed) {
        Outcome.Rejected
      }
    withContext(db.writer) {
      val now = current(entry.commandId) ?: return@withContext
      if (now.attempts != attempt || now.state != OutboxState.Sending) return@withContext
      when (outcome) {
        Outcome.Accepted -> if (now.kind == DISPATCH_KIND) replace(now.copy(state = OutboxState.Accepted)) else remove(now.commandId)
        Outcome.Unknown -> replace(now.copy(state = if (attempt >= MAX_SENDS) OutboxState.Failed else OutboxState.Uncertain))
        Outcome.Rejected -> if (now.kind == DISPATCH_KIND) replace(now.copy(state = OutboxState.Failed)) else remove(now.commandId)
      }
    }
  }

  private enum class Outcome { Accepted, Unknown, Rejected }

  private val awaitingConfirmation = setOf(OutboxState.Sending, OutboxState.Uncertain, OutboxState.Accepted)

  private fun current(commandId: String): OutboxEntry? = _entries.value.firstOrNull { it.commandId == commandId }

  private fun replace(entry: OutboxEntry) {
    persist(entry)
    setInMemory(entry)
  }

  private fun setInMemory(entry: OutboxEntry) {
    _entries.value = _entries.value.map { if (it.commandId == entry.commandId) entry else it }
  }

  private fun remove(commandId: String) {
    deleteRow(commandId)
    forget(commandId)
  }

  private fun forget(commandId: String) {
    _entries.value = _entries.value.filterNot { it.commandId == commandId }
  }

  private fun deleteRow(commandId: String) {
    db.writeBlocking { execute("DELETE FROM outbox WHERE command_id = ?", commandId) }
  }

  private fun persist(entry: OutboxEntry) {
    db.writeBlocking {
      execute(
        "INSERT OR REPLACE INTO outbox(command_id, env, thread, kind, message_id, payload, state, created_at, attempts, first_sent_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        entry.commandId, environmentId.value, entry.threadId.value, entry.kind, entry.messageId, entry.payload.toString(), entry.state.name, entry.createdAtMs, entry.attempts, entry.firstSentAtMs,
      )
    }
  }
}
