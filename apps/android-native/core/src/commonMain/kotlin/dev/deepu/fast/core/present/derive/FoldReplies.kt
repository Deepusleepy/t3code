package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.AssistantPhase
import dev.deepu.fast.core.domain.TurnItem

internal object FoldReplies {
  private sealed interface Reply

  private class Assistant(val id: String, val text: String, val phase: AssistantPhase?, val async: Boolean) : Reply

  private data object Steer : Reply

  private data object QuestionAnswer : Reply

  private data object Pause : Reply

  private data object Reasoning : Reply

  private class Work(val toolName: String?) : Reply

  private val RICH_STRUCTURE = Regex("""(?m)(?:^#{1,6}\s+\S|^```|^\|.+\|\s*$)""")
  private val LIST_ITEM = Regex("""(?m)^\s*(?:[-*+]|\d+\.)\s+\S""")
  private val QUESTION_TOOL = Regex("""(?i)(?:^|[\s._:/-])(?:askuserquestion|ask_question)$""")
  private val PAUSE_TOOL = Regex("""(?i)(?:^|[\s._:/-])(?:askuserquestion|ask_question|request_secret)$""")
  private val HOUSEKEEPING_TOOL =
    Regex(
      """(?i)(?:^|[._:/-])(?:watch_pull_request|unwatch_pull_request|link_pull_requests?|link_issue|t3_background_wait|taskstop|manage_task|t3_preview_close|preview_close|device_close|t3_thread_organize)$""",
    )
  private val INTERIM_START =
    Regex(
      """(?i)^(?:now )?(?:let me|i(?:['’]ll| will| am|['’]m) (?:now |going to )?(?:check|read|look|inspect|run|search|edit|update|fix|test|verify|start|open|create|write|build|investigate|fetch|pull|push|commit|wait|watch|review|compare|trace|find|grep|scan|query|continue|proceed|try|clean|kill|stop)|i(?:['’]m| am) (?:now |still |currently )?(?:checking|reading|looking|inspecting|running|searching|editing|updating|fixing|testing|verifying|starting|opening|creating|writing|building|investigating|fetching|pulling|pushing|committing|waiting|watching|reviewing|comparing|tracing|finding|grepping|scanning|querying|continuing|proceeding|trying|cleaning|killing|stopping))\b""",
    )
  private val ANSWER_OPENER =
    Regex(
      """(?i)^(?:now )?let me\s+(?:just |briefly )?(?:take a (?:moment|second) to )?(?:know|be (?:clear|honest|direct|upfront|explicit)|summari[sz]e|explain|clarify|recap|answer|restate|reiterate)\b""",
    )
  private const val MAX_HOUSEKEEPING_TOOLS = 4
  private const val MIN_ANSWER_LENGTH = 180
  private const val CLASSIFY_MAX_CHARS = 400

  fun retained(entries: List<Entry>, steerIndexes: Set<Int>): Set<String> {
    var assistantCount = 0
    var hasAsyncOrQuestion = false
    for (index in entries.indices) {
      when (val entry = entries[index]) {
        is MessageEntry -> {
          val assistant = entry.assistant
          if (assistant != null) {
            assistantCount++
            if (assistant.asyncDelivery) hasAsyncOrQuestion = true
          }
        }
        is GroupEntry -> {
          if (!hasAsyncOrQuestion && entry.hasQuestionAnswer) hasAsyncOrQuestion = true
        }
      }
    }
    if (assistantCount == 0) return emptySet()
    if (assistantCount == 1 && !hasAsyncOrQuestion && steerIndexes.isEmpty()) return emptySet()
    val replies = ArrayList<Reply>(entries.size + steerIndexes.size)
    for (index in 0..entries.size) {
      if (index in steerIndexes) replies.add(Steer)
      val entry = entries.getOrNull(index) ?: continue
      when (entry) {
        is MessageEntry ->
          entry.assistant?.let { replies.add(Assistant(entry.id, it.text.slice(0, minOf(it.text.length, CLASSIFY_MAX_CHARS + 64)), it.phase, it.asyncDelivery)) }
        is GroupEntry ->
          for (activity in entry.activities) {
            replies.add(
              when {
                activity.questionAnswer != null -> QuestionAnswer
                activity.isReasoning -> Reasoning
                activity.item is TurnItem.UserInputRequest ||
                  activity.item is TurnItem.ApprovalRequest ||
                  activity.item is TurnItem.SecretRequest ||
                  activity.item is TurnItem.LinkRequest ||
                  activity.item is TurnItem.FeedbackRequest ||
                  activity.item is TurnItem.HandoffRequest -> Pause
                else -> Work((activity.item as? TurnItem.DynamicTool)?.toolName)
              },
            )
          }
      }
    }
    return select(replies)
  }

  private fun isAsync(reply: Reply) = reply is Assistant && reply.async

  private fun toolMatches(reply: Reply, pattern: Regex) = reply is Work && reply.toolName != null && pattern.containsMatchIn(reply.toolName)

  private inline fun replyBefore(replies: List<Reply>, index: Int, skip: (Reply) -> Boolean): Assistant? {
    for (cursor in index - 1 downTo 0) {
      val reply = replies[cursor]
      if (reply is Reasoning || skip(reply)) continue
      return reply as? Assistant
    }
    return null
  }

  private fun interimNarration(text: String) = INTERIM_START.containsMatchIn(text) && !ANSWER_OPENER.containsMatchIn(text)

  private fun shortInterimNarration(text: String) =
    text.length < 320 && !text.contains("\n\n") && !RICH_STRUCTURE.containsMatchIn(text) && !LIST_ITEM.containsMatchIn(text) && interimNarration(text)

  private fun thinReply(text: String) = text.length <= 260 && !RICH_STRUCTURE.containsMatchIn(text) && LIST_ITEM.findAll(text).count() < 2

  private fun select(replies: List<Reply>): Set<String> {
    val retained = HashSet<String>()
    replies.forEachIndexed { index, reply ->
      if (isAsync(reply)) {
        retained.add((reply as Assistant).id)
        return@forEachIndexed
      }
      if (reply is QuestionAnswer) {
        val before = replyBefore(replies, index) { isAsync(it) || toolMatches(it, QUESTION_TOOL) }
        if (before != null && before.phase != AssistantPhase.Commentary) retained.add(before.id)
      }
      if (reply is Steer) {
        var crossedPause = false
        val before =
          replyBefore(replies, index) {
            if (isAsync(it)) return@replyBefore true
            val pause = it is Pause || it is QuestionAnswer || toolMatches(it, PAUSE_TOOL)
            crossedPause = crossedPause || pause
            pause
          }
        if (before != null && before.phase != AssistantPhase.Commentary) {
          val text = before.text.trim()
          if (crossedPause || (text.length >= 120 && !shortInterimNarration(text))) retained.add(before.id)
        }
      }
    }
    val terminalIndex = replies.indexOfLast { it is Assistant && !it.async }
    val terminal = replies.getOrNull(terminalIndex) as? Assistant ?: return retained
    val terminalText = terminal.text.trim()
    if (!thinReply(terminalText)) return retained
    var housekeeping = 0
    val before =
      replyBefore(replies, terminalIndex) {
        if (it is Assistant) return@replyBefore it.async || it.text.trim().length < MIN_ANSWER_LENGTH
        if (!toolMatches(it, HOUSEKEEPING_TOOL)) return@replyBefore false
        housekeeping++
        housekeeping <= MAX_HOUSEKEEPING_TOOLS
      }
    if (before == null || before.phase != null) return retained
    val text = before.text.trim()
    if (text.length >= terminalText.length * 1.5 && !shortInterimNarration(text)) retained.add(before.id)
    return retained
  }
}
