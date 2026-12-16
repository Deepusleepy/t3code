package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.present.CallState
import dev.deepu.fast.core.present.CompactionState
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.Steps
import dev.deepu.fast.core.present.WorkAction
import kotlin.math.roundToLong

object OldWords {
  fun say(label: FeedLabel): String =
    when (label) {
      is FeedLabel.Said -> label.text
      is FeedLabel.Thought ->
        when {
          label.live -> "Thinking"
          label.count == 1 -> "Thought"
          else -> "Thought (×${label.count})"
        }
      is FeedLabel.WaitingOn -> if (label.agents == 1) "Waiting on 1 agent" else "Waiting on ${label.agents} agents"
      is FeedLabel.Tally -> tally(label)
      is FeedLabel.Command ->
        when (label.state) {
          CallState.Running -> "Running"
          CallState.Ran -> "Ran"
          CallState.Failed -> "Failed"
          CallState.Declined -> "Declined"
          CallState.Stopped -> "Stopped"
        } + " " + (label.program ?: "command")
      is FeedLabel.Read -> (label.path?.let { "Read $it" } ?: "Read file") + more(label.more)
      is FeedLabel.Search -> {
        val query = label.query
        val glob = label.glob
        val target = label.target
        when {
          query != null && target != null -> "Searched $query in $target"
          glob != null && target != null -> "Searched files $glob in $target"
          glob != null -> "Searched files $glob"
          query != null -> "Searched $query"
          else -> "Searched in $target"
        }
      }
      is FeedLabel.Files -> label.path + more(label.more)
      is FeedLabel.Changed -> if (label.files > 1) "Changed ${label.files} files" else "Changed ${label.file}"
      is FeedLabel.SwitchedTo -> "Switched to ${label.model}"
      is FeedLabel.Compaction ->
        when (label.state) {
          CompactionState.Failed -> "Context compaction failed"
          CompactionState.Stopped -> "Context compaction stopped"
          CompactionState.Running -> "Compacting context"
          CompactionState.Done ->
            if (label.beforeTokens != null && label.afterTokens != null) "Context compacted ${tokens(label.beforeTokens)} → ${tokens(label.afterTokens)} tokens"
            else "Context compacted"
        }
      is FeedLabel.Unknown -> label.type.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
      FeedLabel.Stock.NewSession -> "New session"
      FeedLabel.Stock.Command -> "Command"
      FeedLabel.Stock.WebSearch -> "Searched the web"
      FeedLabel.Stock.FileSearch -> "Searched files"
      FeedLabel.Stock.ToolCall -> "Tool call"
      FeedLabel.Stock.ApprovalRequested -> "Approval requested"
      FeedLabel.Stock.InputRequested -> "Input requested"
      FeedLabel.Stock.Checkpoint -> "Checkpoint captured"
      FeedLabel.Stock.InterruptRequested -> "Interrupt requested"
      FeedLabel.Stock.RunInterrupted -> "Run interrupted"
      FeedLabel.Stock.UsageLimit -> "Usage limit reached"
      FeedLabel.Stock.ProviderError -> "Provider error"
      FeedLabel.Stock.Handoff -> "Context handed off"
      FeedLabel.Stock.Fork -> "Thread forked"
      FeedLabel.Stock.ThreadCreated -> "Thread created"
      FeedLabel.Stock.FeedbackRequest -> "Feedback request"
      FeedLabel.Stock.MoveThread -> "Move this thread"
      FeedLabel.Stock.LinkAccount -> "Link account"
      FeedLabel.Stock.ProposedPlan -> "Proposed plan"
      FeedLabel.Stock.PlanUpdated -> "Plan updated"
      FeedLabel.Stock.UserMessage -> "User message"
      FeedLabel.Stock.AssistantMessage -> "Assistant message"
      FeedLabel.Stock.Subagent -> "Subagent"
    }

  private fun more(count: Int) = if (count > 0) " +$count more" else ""

  private fun tally(label: FeedLabel.Tally): String {
    val first = steps(label.first)
    val second = label.second?.let { steps(it).replaceFirstChar { char -> char.lowercaseChar() } } ?: return first
    if (label.others <= 0) return "$first and $second"
    val others = if (label.others == 1) "performed 1 other action" else "performed ${label.others} other actions"
    return "$first, $second, and $others"
  }

  private fun steps(steps: Steps): String {
    val n = steps.count
    fun plural(one: String, other: String) = if (n == 1) one else other
    return when (steps.action) {
      WorkAction.Read -> plural("Read 1 file", "Read $n files")
      WorkAction.Edit -> plural("Changed 1 file", "Changed $n files")
      WorkAction.Command -> plural("Ran 1 command", "Ran $n commands")
      WorkAction.ThreadCreate -> plural("Created 1 thread", "Created $n threads")
      WorkAction.WebSearch -> plural("Searched the web 1 time", "Searched the web $n times")
      WorkAction.FileSearch -> "Searched files"
      WorkAction.CodeSearch -> plural("Searched code 1 time", "Searched code $n times")
      WorkAction.Tool -> plural("Used 1 tool", "Used $n tools")
      WorkAction.Update -> plural("Received 1 update", "Received $n updates")
    }
  }

  private fun tokens(count: Long): String =
    when {
      count >= 1_000_000 -> decimal(count / 1_000_000.0) + "M"
      count >= 1_000 -> decimal(count / 1_000.0) + "K"
      else -> count.toString()
    }

  private fun decimal(value: Double): String {
    val tenths = (value * 10).roundToLong()
    return if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
  }
}
