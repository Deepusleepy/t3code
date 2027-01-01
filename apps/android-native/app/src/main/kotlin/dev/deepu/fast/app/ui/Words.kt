package dev.deepu.fast.app.ui

import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.CallState
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChildKind
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.CompactionState
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.ParentLink
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.Refusal
import dev.deepu.fast.core.present.RequestType
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.Steps
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.ThreadWorkspace
import dev.deepu.fast.core.present.WorkAction
import dev.deepu.fast.core.present.mayHaveLanded
import dev.deepu.fast.core.runtime.ChildAnswer
import kotlin.math.roundToLong
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.RunningWork
import dev.deepu.fast.core.present.RunningKind
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.ThreadHeader
import dev.deepu.fast.core.domain.RuntimeMode

object Words {
  const val MESSAGE_TOO_LONG = "A message holds 120,000 characters. Shorten it first."

  fun say(label: FeedLabel): String =
    when (label) {
      is FeedLabel.Said -> label.text
      is FeedLabel.StoppedBeforeApproval -> label.tool?.let { "Stopped before approval · $it" } ?: "Stopped before approval"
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
      is FeedLabel.Read -> (label.path?.let { "Read ${displayPath(it)}" } ?: "Read file") + more(label.more)
      is FeedLabel.Search -> {
        val query = label.query
        val glob = label.glob
        val target = label.target?.let(::displayPath)
        when {
          query != null && target != null -> "Searched $query in $target"
          glob != null && target != null -> "Searched files $glob in $target"
          glob != null -> "Searched files $glob"
          query != null -> "Searched $query"
          else -> "Searched in $target"
        }
      }
      is FeedLabel.Files -> displayPath(label.path) + more(label.more)
      is FeedLabel.FileChanged ->
        when (label.state) {
          CallState.Running -> (if (label.created) "Creating " else "Editing ") + displayPath(label.path)
          CallState.Ran -> (if (label.created) "Created " else "Edited ") + displayPath(label.path)
          CallState.Failed -> (if (label.created) "Failed to create " else "Failed to edit ") + displayPath(label.path)
          CallState.Declined -> "Declined · ${displayPath(label.path)}"
          CallState.Stopped -> "Stopped · ${displayPath(label.path)}"
        }
      is FeedLabel.Described ->
        when (label.state) {
          CallState.Running -> "Running · ${label.text}"
          CallState.Ran -> label.text
          CallState.Failed -> "Failed · ${label.text}"
          CallState.Declined -> "Declined · ${label.text}"
          CallState.Stopped -> "Stopped · ${label.text}"
        }
      is FeedLabel.Changed -> if (label.files > 1) "Changed ${label.files} files" else "Changed ${label.file}"
      is FeedLabel.SwitchedTo -> "Switched to ${label.model}"
      is FeedLabel.Compaction ->
        when (label.state) {
          CompactionState.Failed -> "Context compaction failed"
          CompactionState.Stopped -> "Context compaction stopped"
          CompactionState.Running -> "Compacting context"
          CompactionState.Done -> {
            val before = label.beforeTokens
            val after = label.afterTokens
            if (before != null && after != null) "Context compacted ${tokens(before)} → ${tokens(after)} tokens" else "Context compacted"
          }
        }
      is FeedLabel.Unknown -> label.type.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
      FeedLabel.Stock.NewSession -> "New session"
      FeedLabel.Stock.Command -> "Command"
      FeedLabel.Stock.WebSearch -> "Searched the web"
      FeedLabel.Stock.FileSearch -> "Searched files"
      FeedLabel.Stock.ToolCall -> "Tool call"
      FeedLabel.Stock.ApprovalRequested -> "Approval requested"
      FeedLabel.Stock.InputRequested -> "Input requested"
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
      FeedLabel.Stock.UserMessage -> "User message"
      FeedLabel.Stock.AssistantMessage -> "Assistant message"
      FeedLabel.Stock.Subagent -> "Subagent"
      FeedLabel.Stock.ThreadMoved -> "Thread moved"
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

  private fun tokens(count: Long): String {
    if (count < 1_000) return count.toString()
    val tenthsOfThousands = (count / 100.0).roundToLong()
    if (tenthsOfThousands < 10_000) return oneDecimal(tenthsOfThousands) + "K"
    return oneDecimal((count / 100_000.0).roundToLong()) + "M"
  }

  private fun oneDecimal(tenths: Long): String = if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"

  fun runFold(row: RunFoldRow, nowEpochMs: Long): String {
    val start = row.startedAtEpochMs
    val end = if (row.kind == FoldKind.Working) nowEpochMs else row.endedAtEpochMs
    val duration = if (start != null && end != null) duration(end - start) else null
    return when (row.kind) {
      FoldKind.Working -> if (duration != null) "Working for $duration" else "Working"
      FoldKind.Worked -> if (duration != null) "Worked for $duration" else "Worked"
      FoldKind.Stopped -> if (duration != null) "You stopped after $duration" else "You stopped this response"
      FoldKind.Continued -> if (duration != null) "Continued for $duration" else "Continued"
      FoldKind.Pending -> "Pending"
    }
  }

  fun duration(durationMs: Long): String {
    if (durationMs < 0) return "0ms"
    if (durationMs < 1_000) return "${maxOf(1L, durationMs)}ms"
    if (durationMs < 10_000) {
      val tenths = (durationMs / 100.0).roundToLong()
      return if (tenths % 10 == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    val totalSeconds = (durationMs / 1_000.0).roundToLong()
    if (totalSeconds < 60) return "${totalSeconds}s"
    val hours = totalSeconds / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    if (hours == 0L) return "${minutes}m ${seconds}s"
    if (minutes > 0) return "${hours}h ${minutes}m ${seconds}s"
    return if (seconds > 0) "${hours}h ${seconds}s" else "${hours}h"
  }

  const val PUSH_HOOKS_QUESTION = "Run this repository's push hooks?"

  const val FULL_ACCESS_OVERRIDE_QUESTION = "Why am I being asked this?"

  fun pushHookRows(hooks: PushHooks): List<Pair<String, String>> =
    buildList {
      add("Branch" to hooks.branch)
      for (file in hooks.files) add("Hook file" to file)
      for (hook in hooks.commands) add("Configured hook" to "${hook.name}  ${hook.command}")
    }

  fun fullAccessOverride(override: FullAccessOverride): String =
    when (override) {
      FullAccessOverride.AskRule ->
        "Full access skips approvals, but an ask rule in the agent's own settings matches this action, so it still asks. Remove or narrow that rule to stop these prompts."
      FullAccessOverride.ProviderCheck ->
        "Full access skips approvals, but the agent still stops for a few safety checks of its own that no setting can skip, such as a delete whose path it can't verify. T3 Code can't turn these off, so check the request and approve it if it's what you expect."
    }

  const val FROM_THIS_THREAD = "From this thread"

  fun child(child: AskingChild): String = child.title.ifBlank { if (child.kind == ChildKind.SideChat) "Side chat" else "Subagent" }

  fun approvalFrom(child: AskingChild): String = "Approval from ${child(child)}"

  fun childAnswer(answer: ChildAnswer): String {
    val outcome = if (answer.operation.phase == OperationPhase.Over) "This request is over; your answer may not have been used" else phase(answer.operation)
    return "${child(answer.child)} · ${operation(answer.operation)} · $outcome"
  }

  fun operation(operation: OperationModel): String =
    action(operation.kind) + (operation.decision?.let { ": " + decision(it) } ?: "")

  fun notAnswerable(status: ThreadStatus): String =
    when (status) {
      ThreadStatus.Current -> "Answering this is not in this app yet. Use T3 Code on the host."
      ThreadStatus.Opening, ThreadStatus.Syncing, ThreadStatus.Recovering -> "Still syncing. You can answer once it catches up."
      ThreadStatus.Offline, ThreadStatus.Retrying, ThreadStatus.Paused -> "Offline. You can answer once it reconnects."
      ThreadStatus.Deleted, ThreadStatus.Forbidden, ThreadStatus.Failed, ThreadStatus.Unpaired -> status(status).orEmpty()
    }

  fun childAsk(child: AskingChild): String {
    val who = child(child)
    return if (child.ask == ChildAsk.Approval) "Approval needed in $who" else "$who needs your input"
  }

  fun guest(name: String): String = "Guest: $name"

  fun agent(title: String?): String = if (title != null) "From $title" else "From another agent"

  fun parentOf(parent: ParentLink): String =
    if (parent.kind == ChildKind.SideChat) "Side chat of ${parent.title.ifBlank { "a thread" }}" else "Subagent of ${parent.title.ifBlank { "a thread" }}"

  fun access(mode: RuntimeMode): String =
    when (mode) {
      RuntimeMode.ApprovalRequired -> "Ask first"
      RuntimeMode.AutoAcceptEdits -> "Accept edits"
      RuntimeMode.Auto -> "Auto"
      RuntimeMode.FullAccess, RuntimeMode.Unknown -> "Full access"
    }

  private val homePrefix = Regex("""^(?:/Users/|/home/|(?i:[a-z]:[\\/]Users[\\/]))[^\\/]+(?:[\\/]+|$)""")

  private fun displayPath(path: String) = path.replaceFirst(homePrefix, "").ifEmpty { "~" }

  /** The end of [path] that tells folders with one name apart: its last two parts. */
  fun shortPath(path: String): String {
    val safe = displayPath(path)
    val parts = safe.trimEnd('/', '\\').split('/', '\\').filter { it.isNotEmpty() }
    return if (parts.size <= 2) safe else "…/" + parts.takeLast(2).joinToString("/")
  }

  /** Where a thread runs, for one line that may be cut at its end: workspace, access and Plan come before the names, which can be long. */
  fun place(header: ThreadHeader, host: String?): String? =
    listOfNotNull(runsAs(header), host, header.projectRoot?.let(::shortPath), header.branch).takeIf { header.projectRoot != null || header.runtime != null }?.joinToString(" · ")

  /** All of [place] uncut, one thing a line, with whole paths. */
  fun placeInFull(header: ThreadHeader, host: String?): String =
    listOfNotNull(runsAs(header), host?.let { "Host: $it" }, header.projectRoot?.let { "Project: ${displayPath(it)}" }, header.worktreePath?.let { "Worktree: ${displayPath(it)}" }, header.branch?.let { "Branch: $it" }).joinToString("\n")

  private fun runsAs(header: ThreadHeader): String? =
    listOfNotNull(header.workspace?.let(::workspace), header.runtime?.let(::access), "Plan".takeIf { header.plan }).joinToString(" · ").ifEmpty { null }

  private fun workspace(workspace: ThreadWorkspace): String =
    when (workspace) {
      ThreadWorkspace.Checkout -> "Checkout"
      ThreadWorkspace.WorktreeComing -> "New worktree"
      ThreadWorkspace.WorktreeMissing -> "Worktree not made"
      ThreadWorkspace.Worktree -> "Worktree"
    }

  fun status(status: ThreadStatus): String? =
    when (status) {
      ThreadStatus.Opening -> "Opening…"
      ThreadStatus.Syncing -> "Syncing messages…"
      ThreadStatus.Current -> null
      ThreadStatus.Offline -> "Offline"
      ThreadStatus.Retrying -> "Reconnecting…"
      ThreadStatus.Paused -> "Paused"
      ThreadStatus.Recovering -> "Catching up…"
      ThreadStatus.Deleted -> "This thread was deleted"
      ThreadStatus.Forbidden -> "No access to this thread"
      ThreadStatus.Failed -> "Could not sync messages"
      ThreadStatus.Unpaired -> "Pair this host again"
    }

  fun requestType(type: RequestType): String =
    when (type) {
      RequestType.Command -> "Run a command"
      RequestType.FileChange -> "Change files"
      RequestType.FileRead -> "Read files"
      RequestType.Permission -> "Grant a permission"
      RequestType.McpElicitation -> "A tool needs input"
      RequestType.UserInput -> "Input needed"
      RequestType.DynamicToolCall -> "Use a tool"
      RequestType.AuthRefresh -> "Sign in again"
      RequestType.Other -> "Approval needed"
    }

  fun choice(kind: ChoiceKind): String =
    when (kind) {
      ChoiceKind.AllowOnce -> "Allow once"
      ChoiceKind.AllowForSession -> "Allow for this session"
      ChoiceKind.AllowAlways -> "Always allow"
      ChoiceKind.Decline -> "Decline"
      ChoiceKind.Cancel -> "Cancel"
    }

  fun decision(summary: DecisionSummary): String =
    when (summary) {
      DecisionSummary.Stop -> "Stop"
      DecisionSummary.Dismiss -> "Dismissed"
      DecisionSummary.ResumeQueue -> "Resume queue"
      DecisionSummary.CancelQueued -> "Take out of the queue"
      DecisionSummary.SendQueued -> "Send now"
      DecisionSummary.MoveQueued -> "Move in the queue"
      is DecisionSummary.EditQueued -> summary.text
      is DecisionSummary.Respond -> (summary.label ?: choice(summary.choice)) + (summary.feedback?.let { ": $it" } ?: "")
      is DecisionSummary.Answer -> summary.answers.joinToString("; ") { it.choices.joinToString(", ").ifEmpty { "No answer" } }
    }

  fun action(kind: ActionKind): String =
    when (kind) {
      ActionKind.Send -> "Message"
      ActionKind.Stop -> "Stop"
      ActionKind.Respond -> "Decision"
      ActionKind.Answer -> "Answer"
      ActionKind.Dismiss -> "Dismissal"
      ActionKind.ResumeQueue -> "Resume queue"
      ActionKind.CancelQueued -> "Take out of the queue"
      ActionKind.SendQueued -> "Send now"
      ActionKind.MoveQueued -> "Move in the queue"
      ActionKind.EditQueued -> "Edit of a queued message"
      ActionKind.Unreadable -> "Saved action this version can't read"
    }

  fun phase(operation: OperationModel): String {
    val waiting = operation.waitingOn
    return when (operation.phase) {
      OperationPhase.Sending -> "Sending"
      OperationPhase.Sent -> "Sent"
      OperationPhase.Waiting -> if (waiting != null) waiting(waiting) else "Waiting to send"
      OperationPhase.Resending -> "No reply yet; " + (if (waiting != null) waiting(waiting).replaceFirstChar { it.lowercaseChar() } else "sending again")
      OperationPhase.Checking -> "Checking whether it went through"
      OperationPhase.NoReply -> "No reply; it may have gone through"
      OperationPhase.NotSent -> if (waiting == WaitReason.UploadFailed) "Not sent; an image could not be uploaded" else "Not sent"
      OperationPhase.Rejected -> operation.hostMessage ?: "The host refused it"
      OperationPhase.Held -> "Not sent yet"
      OperationPhase.Over -> "No longer needed"
      OperationPhase.Refused -> operation.refusal?.let(::refusal) ?: "Not sent"
    }
  }

  fun waiting(reason: WaitReason): String =
    when (reason) {
      WaitReason.NoSession -> "Waiting for the connection"
      WaitReason.SessionChanged -> "The connection restarted; tap to send again"
      WaitReason.GrantReplaced -> "This host was paired again"
      WaitReason.ThreadNotCurrent -> "Waiting for the thread to catch up"
      WaitReason.AccessDenied -> "The host refused access"
      WaitReason.Storage -> "Could not save on this device"
      WaitReason.WouldStartPaused -> "Sending also starts paused messages; tap Retry to send"
      WaitReason.Uploading -> "Uploading images"
      WaitReason.UploadFailed -> "An image could not be uploaded"
    }

  fun refusal(refusal: Refusal): String =
    when (refusal) {
      Refusal.Offline -> "Offline. Reconnect to change the queue."
      Refusal.NotCurrent -> "The thread changed; check it and try again"
      Refusal.ThreadDeleted -> "This thread was deleted"
      Refusal.Forbidden -> "No access to this thread"
      Refusal.RunEnded -> "The run already ended"
      Refusal.RunNotExecuting -> "The run is not running"
      Refusal.AgentBusy -> "The agent is still stopping"
      Refusal.UnknownRequest -> "The host no longer has this request"
      Refusal.RequestClosed -> "This request was already answered"
      Refusal.RequestChanged -> "This request changed; check it again"
      Refusal.PromptNotShown -> "Answer the question shown"
      Refusal.NotAnswerable -> "This can't be answered from this app"
      Refusal.NothingHeld -> "The queue is not paused"
      Refusal.NotQueued -> "This message is no longer queued"
      Refusal.Unpaired -> "Pair this host again"
      Refusal.StaleDraft -> "The message changed; check it and send again"
      Refusal.Storage -> "Could not save on this device"
      Refusal.EarlierAnswer -> "Not sent; your earlier answer went first"
    }

  fun queue(queue: QueueModel): String {
    val count = queue.messages.size
    val what = if (count == 1) "1 queued message" else "$count queued messages"
    return if (queue.held) "Queue paused · $what" else what
  }

  fun queuedLine(message: QueuedMessage): String = message.text.trim().substringBefore('\n').ifEmpty { if (message.images.size == 1) "1 photo" else if (message.images.isEmpty()) "Queued message" else "${message.images.size} photos" }

  fun running(works: List<RunningWork>): String? {
    if (works.isEmpty()) return null
    works.singleOrNull()?.let { return it.label ?: runningKind(it.kind, 1) }
    return RunningKind.entries.mapNotNull { kind -> works.count { it.kind == kind }.takeIf { it > 0 }?.let { runningKind(kind, it) } }.joinToString(" · ")
  }

  fun runningKind(kind: RunningKind, count: Int): String {
    val one =
      when (kind) {
        RunningKind.Command -> "command"
        RunningKind.Watch -> "watch"
        RunningKind.Subagent -> "subagent"
        RunningKind.Task -> "task"
      }
    return if (count == 1) "1 $one" else if (kind == RunningKind.Watch) "$count watches" else "$count ${one}s"
  }

  fun placeholder(composer: ComposerModel): String =
    when (composer.offer) {
      SendOffer.Send, SendOffer.Unavailable -> "Ask anything"
      SendOffer.Steer -> "Steer or queue a follow-up"
      SendOffer.Queue -> "Queue a follow-up"
      SendOffer.Redirect -> "Type to decline and redirect"
      SendOffer.Answer -> "Type your answer"
    }

  fun offer(offer: SendOffer): String =
    when (offer) {
      SendOffer.Send, SendOffer.Unavailable -> "Send"
      SendOffer.Steer -> "Send to the agent now"
      SendOffer.Queue -> "Send later"
      SendOffer.Redirect -> "Decline and send"
      SendOffer.Answer -> "Send as the answer"
    }

  fun offerDetail(offer: SendOffer): String? =
    when (offer) {
      SendOffer.Queue -> "It waits until the agent is done"
      else -> null
    }

  fun followUp(followUp: FollowUp): String =
    when (followUp) {
      FollowUp.Steer -> "Messages go to it right away. Hold Send to queue one."
      FollowUp.Queue -> "Messages wait until it is done. Hold Send to send one right away."
    }

  fun forget(operation: OperationModel): String = if (operation.mayHaveLanded) "Forget" else "Discard"

  fun releases(count: Int): String = if (count == 1) "Sending also starts 1 paused message" else "Sending also starts $count paused messages"

  fun target(mode: SendMode, label: String?): String? =
    when (mode) {
      SendMode.Auto, SendMode.SteerNow -> null
      SendMode.Queue -> "Queued"
      is SendMode.Steer -> "Steers " + (label ?: "the running reply")
      is SendMode.Restart -> "Restarts " + (label ?: "the running reply")
    }
}
