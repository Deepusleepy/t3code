package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.wire.IsoTime
import dev.deepu.fast.core.wire.JsonWriter.quote

class ConversationCall(val method: String, val payload: String)

private fun id(value: String): String {
  require(value.isNotBlank() && value == value.trim())
  return quote(value)
}

private fun dispatch(type: String, commandId: String, fields: String) =
  ConversationCall(CommandWire.DISPATCH, """{"type":"$type","commandId":${id(commandId)},$fields}""")

sealed interface ForkPoint {
  data object Latest : ForkPoint
  data class Reply(val runId: RunId) : ForkPoint
  data class Checkpoint(val checkpointId: String) : ForkPoint
}

data class ThreadFork(
  val commandId: String,
  val source: ThreadRef,
  val target: ThreadId,
  val point: ForkPoint = ForkPoint.Latest,
  val title: String? = null,
  val sideChat: Boolean = false,
) {
  init {
    require(source.threadId != target && (!sideChat || point == ForkPoint.Latest))
  }

  fun command(): ConversationCall {
    val from = when (point) {
      ForkPoint.Latest -> """{"type":"latest_stable"}"""
      is ForkPoint.Reply -> """{"type":"run","runId":${id(point.runId.value)}}"""
      is ForkPoint.Checkpoint -> """{"type":"checkpoint","checkpointId":${id(point.checkpointId)}}"""
    }
    return dispatch("thread.fork", commandId, buildString {
      append(""""createdBy":"user","creationSource":"mobile","sourceThreadId":${id(source.threadId.value)}""")
      append(""","targetThreadId":${id(target.value)},"sourcePoint":$from""")
      if (sideChat) append(""","sideChat":true""")
      if (!title.isNullOrBlank()) append(""","title":${quote(title.trim())}""")
    })
  }

  fun firstMessage(question: String): MessageCommand {
    require(sideChat && question.isNotBlank() && question.length <= CommandWire.MAX_TEXT_CHARS)
    return MessageCommand(target, question, emptyList(), SendMode.Auto)
  }
}

data class SideChat(val parent: ThreadRef, val id: ThreadId, val title: String, val running: Boolean = false)

data class Conversation(
  val parent: ThreadRef,
  val chats: List<SideChat> = emptyList(),
  val open: ThreadId? = null,
  val pending: ThreadFork? = null,
) {
  fun begin(fork: ThreadFork): Conversation {
    require(fork.source == parent && (pending == null || pending == fork))
    require(chats.none { it.id == fork.target })
    return copy(pending = fork)
  }

  fun complete(commandId: String, succeeded: Boolean): Conversation {
    val fork = pending?.takeIf { it.commandId == commandId } ?: return this
    val done = copy(pending = null)
    if (!succeeded || !fork.sideChat) return done
    val chat = chats.find { it.id == fork.target }
      ?: SideChat(parent, fork.target, fork.title.orEmpty().trim().ifEmpty { "Side chat" })
    return done.update(chat).select(chat.id)
  }

  fun update(environment: EnvironmentId, thread: ThreadSummary): Conversation {
    if (environment != parent.environmentId) return this
    if (thread.lineage.parent != parent.threadId || thread.lineage.kind != LineageKind.SideChat ||
      thread.archivedAt.isPresent || thread.deletedAt.isPresent
    ) return remove(thread.id)
    val running = thread.activityLive ?: thread.status.isExecuting
    return update(SideChat(parent, thread.id, thread.title, running))
  }

  fun update(chat: SideChat): Conversation {
    if (chat.parent != parent || chat.id == parent.threadId) return this
    val index = chats.indexOfFirst { it.id == chat.id }
    if (index < 0) return copy(chats = listOf(chat) + chats)
    if (chats[index] == chat) return this
    return copy(chats = chats.toMutableList().apply { set(index, chat) })
  }

  fun remove(id: ThreadId): Conversation {
    if (pending?.target != id && chats.none { it.id == id }) return this
    return copy(
      chats = chats.filterNot { it.id == id },
      open = open?.takeUnless { it == id },
      pending = pending?.takeUnless { it.target == id },
    )
  }

  fun select(id: ThreadId?): Conversation {
    require(id == null || chats.any { it.id == id })
    return copy(open = id)
  }
}

sealed interface StopTarget {
  val threadId: ThreadId
  val subagentId: String

  data class Agent(
    override val threadId: ThreadId,
    override val subagentId: String,
    val runId: RunId?,
    val appOwnedChild: ThreadId?,
  ) : StopTarget {
    init {
      require(appOwnedChild != threadId && (runId != null || appOwnedChild != null))
    }

    fun stop(commandId: String) = buildList {
      if (runId != null) {
        val taskId = if (appOwnedChild == null) commandId else "$commandId:parent"
        add(dispatch("subagent.stop", taskId, """${fields()},"runId":${id(runId.value)}"""))
      }
      if (appOwnedChild != null) {
        add(dispatch("thread.stop", commandId, """"threadId":${id(appOwnedChild.value)}"""))
      }
    }
  }

  data class Workflow(override val threadId: ThreadId, override val subagentId: String) : StopTarget {
    fun stop() = ConversationCall("orchestration.stopWorkflow", "{${fields()}}")
  }
}

private fun StopTarget.fields() = """"threadId":${id(threadId.value)},"subagentId":${id(subagentId)}"""

enum class ResumeAction { Now, AtReset, Cancel }

data class RateLimit(
  val threadId: ThreadId,
  val runId: RunId,
  val resetAt: String,
  val autoResume: Boolean = false,
) {
  val resetMs = IsoTime.parse(resetAt, 0, resetAt.length)

  init {
    require(resetMs > Timestamp.MALFORMED)
  }

  fun action(nowMs: Long) = when {
    autoResume -> ResumeAction.Cancel
    nowMs >= resetMs -> ResumeAction.Now
    else -> ResumeAction.AtReset
  }

  fun toggle(commandId: String): ConversationCall {
    val recovery = """{"runId":${id(runId.value)},"resetAt":${quote(resetAt)},"autoResume":${!autoResume}}"""
    return dispatch("thread.metadata.update", commandId, """"threadId":${id(threadId.value)},"limitRecovery":$recovery""")
  }
}
