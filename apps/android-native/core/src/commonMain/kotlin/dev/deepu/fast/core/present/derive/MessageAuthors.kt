package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.MessageAuthor

internal class Authored(val author: MessageAuthor?, val text: String)

internal object MessageAuthors {
  private const val LEGACY_AUTOMATION_START = "[Triggered by schedule task: "
  private val LEGACY_AUTOMATION_PREFIX = Regex("^\\[Triggered by schedule task: [^\\r\\n]+]\\r?\\n\\r?\\n")
  private val LEGACY_AUTOMATION_MESSAGE_ID = Regex("^scheduled-task-message:(.+):\\d+:(?:scheduled|manual)$")
  private val THREAD_MOVE_MESSAGE_ID = Regex("^thread:import:[0-9a-f]+:continue$")

  fun isThreadMove(message: TurnItem.UserMessage): Boolean =
    message.sender?.linked != null && THREAD_MOVE_MESSAGE_ID.matches(message.messageId.value)

  fun of(message: TurnItem.UserMessage): Authored {
    val sender = message.sender
    val text = message.text
    sender?.guest?.let { return Authored(MessageAuthor.Guest(it.name), it.text) }
    if (sender?.scheduledTaskId != null) return Authored(MessageAuthor.Automation, text)
    val agent = message.createdBy == "agent"
    val legacy = if (text.startsWith(LEGACY_AUTOMATION_START)) LEGACY_AUTOMATION_PREFIX.find(text) else null
    if (legacy != null && (agent || LEGACY_AUTOMATION_MESSAGE_ID.matches(message.messageId.value))) return Authored(MessageAuthor.Automation, text.substring(legacy.range.last + 1))
    if (!agent) return Authored(null, text)
    if (message.creationSource == "server") return Authored(MessageAuthor.T3Code, text)
    val linked = sender?.linked
    val author =
      if (linked != null) MessageAuthor.Agent(linked.threadId, linked.environmentId, linked.title.trim().ifEmpty { null })
      else MessageAuthor.Agent(sender?.thread, null, null)
    return Authored(author, text)
  }
}
