package dev.deepu.fast.app.actions

import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ActionState
import dev.deepu.fast.core.actions.Stake
import dev.deepu.fast.core.actions.StopOutcome
import dev.deepu.fast.core.actions.ThreadCommand

object ActionWords {
  fun line(action: ActionState): String = line(action.command, action.title, action.phase)

  fun line(command: ThreadCommand, title: String?, phase: ActionPhase): String =
    when (phase) {
      ActionPhase.Sending -> doing(command, title) + "…"
      ActionPhase.Waiting -> doing(command, title) + " once the host is back"
      is ActionPhase.Failed -> "Couldn't " + toDo(command, title) + ". " + reason(command, phase)
      is ActionPhase.Stopped -> stopped(phase)
    }

  /** [until] reads on after "Snoozed", such as "until 18:00". */
  fun done(command: ThreadCommand, title: String?, until: String? = null, waits: Boolean = false): String {
    val named = quoted(title)
    val done =
      when (command) {
        ThreadCommand.Settle -> "Settled$named"
        ThreadCommand.Unsettle -> "Back in the list$named"
        is ThreadCommand.Snooze -> "Snoozed$named" + if (until == null) "" else " $until"
        ThreadCommand.Wake -> "Woke$named"
        ThreadCommand.Pin -> "Pinned$named"
        ThreadCommand.Unpin -> "Unpinned$named"
        ThreadCommand.MarkUnread -> "Marked$named unread"
        ThreadCommand.Archive -> "Archived$named"
        ThreadCommand.Unarchive -> "Restored$named"
        is ThreadCommand.Undo -> "Undone$named"
        ThreadCommand.Delete -> "Deleted$named"
        is ThreadCommand.Rename -> "Renamed to “${command.title}”"
        is ThreadCommand.ForceStop -> "Force stopped"
        is ThreadCommand.RetrySetup -> "Setting up again"
      }
    return if (waits) "$done. The host gets it once it is back." else done
  }

  /** Why the menu cannot offer something now. */
  fun block(reason: ActionFailure?): String? =
    when (reason) {
      null -> null
      ActionFailure.Working -> "Stop it first"
      ActionFailure.AsksYou -> "Answer it first"
      ActionFailure.GuestWaits -> "Answer its guest first"
      ActionFailure.SubagentsWorking -> "Its subagents are still working"
      ActionFailure.Unsent -> "Your message has not gone out yet"
      else -> "Not now"
    }

  /** What settling leaves waiting or ends, one sentence each. */
  fun settling(stakes: Set<Stake>): List<String> =
    stakes.mapNotNull {
      when (it) {
        Stake.Work -> "Its background work stops."
        Stake.ChildQuestion -> "A question from inside it stays unanswered."
        Stake.GuestMessage -> "Its guest's message stays unanswered."
        else -> null
      }
    }

  /** What archiving ends for good, one sentence each. */
  fun archiving(stakes: Set<Stake>): List<String> =
    stakes.mapNotNull {
      when (it) {
        Stake.Work -> "Its background work stops."
        Stake.Question -> "Its question to you is dropped."
        Stake.ChildQuestion -> "A question from inside it stays unanswered."
        Stake.QueuedMessage -> "Its queued message is not sent."
        Stake.GuestLink -> "Its guest link stops working."
        else -> null
      }
    } + "Undo brings back the thread, not these."

  /** What goes with a thread that is deleted. [stakes] is null for a thread the list does not hold. */
  fun deleting(stakes: Map<Stake, Int>?): List<String> {
    if (stakes == null) return listOf("The host deletes it for good.", "Any side chats and subagents go with it.")
    val inside = listOfNotNull(stakes[Stake.SideChats]?.let { counted(it, "side chat") }, stakes[Stake.Subagents]?.let { counted(it, "subagent") })
    val alone = stakes.values.sum() - (stakes[Stake.Work] ?: 0) == 1
    return listOfNotNull(
      "The host deletes it for good.",
      if (inside.isEmpty()) null else "Its ${inside.joinToString(" and ")} ${if (alone) "goes" else "go"} with it.",
      if (Stake.Work in stakes) "Work still running stops." else null,
    )
  }

  private fun counted(count: Int, what: String): String = if (count == 1) what else "$count ${what}s"

  private fun doing(command: ThreadCommand, title: String?): String {
    val named = quoted(title)
    return when (command) {
      ThreadCommand.Settle -> "Settling$named"
      ThreadCommand.Unsettle -> "Un-settling$named"
      is ThreadCommand.Snooze -> "Snoozing$named"
      ThreadCommand.Wake -> "Waking$named"
      ThreadCommand.Pin -> "Pinning$named"
      ThreadCommand.Unpin -> "Unpinning$named"
      ThreadCommand.MarkUnread -> "Marking$named unread"
      ThreadCommand.Archive -> "Archiving$named"
      ThreadCommand.Unarchive -> "Restoring$named"
      is ThreadCommand.Undo -> "Undoing$named"
      ThreadCommand.Delete -> "Deleting$named"
      is ThreadCommand.Rename -> "Renaming$named"
      is ThreadCommand.ForceStop -> "Force stopping$named"
      is ThreadCommand.RetrySetup -> "Retrying setup" + of(title)
    }
  }

  private fun toDo(command: ThreadCommand, title: String?): String {
    val named = quoted(title)
    return when (command) {
      ThreadCommand.Settle -> "settle$named"
      ThreadCommand.Unsettle -> "un-settle$named"
      is ThreadCommand.Snooze -> "snooze$named"
      ThreadCommand.Wake -> "wake$named"
      ThreadCommand.Pin -> "pin$named"
      ThreadCommand.Unpin -> "unpin$named"
      ThreadCommand.MarkUnread -> "mark$named unread"
      ThreadCommand.Archive -> "archive$named"
      ThreadCommand.Unarchive -> "restore$named"
      is ThreadCommand.Undo -> "undo ${doing(command.of, title).replaceFirstChar(Char::lowercase)}"
      ThreadCommand.Delete -> "delete$named"
      is ThreadCommand.Rename -> "rename$named"
      is ThreadCommand.ForceStop -> "force stop$named"
      is ThreadCommand.RetrySetup -> "retry setup" + of(title)
    }
  }

  private fun reason(command: ThreadCommand, failed: ActionPhase.Failed): String =
    when (failed.reason) {
      ActionFailure.Offline -> "The host can't be reached."
      ActionFailure.Refused -> failed.message?.let { if (it.endsWith('.')) it else "$it." } ?: if (command is ThreadCommand.RetrySetup) "The host has no setup to run again here." else "The host said no."
      ActionFailure.Unconfirmed -> "The host didn't answer. The list shows what it has."
      ActionFailure.NotPermitted -> "Pair this device again to do that."
      ActionFailure.Unsupported -> "This host doesn't offer it."
      ActionFailure.Unreadable -> "The host's answer couldn't be read."
      ActionFailure.Working -> "It is still working, so stop it first."
      ActionFailure.AsksYou -> "It is waiting for your answer."
      ActionFailure.GuestWaits -> "A guest's message is waiting for you."
      ActionFailure.SubagentsWorking -> "Its subagents are still working."
      ActionFailure.Unsent -> "Your message to it has not gone out yet."
      ActionFailure.TimePassed -> "That time has already passed."
      ActionFailure.MovedOn -> "It changed meanwhile."
      ActionFailure.NotSaved -> "This phone couldn't save it."
    }

  private fun stopped(stopped: ActionPhase.Stopped): String =
    when (stopped.outcome) {
      StopOutcome.Killed -> "Force stopped. The agent's processes were ended."
      StopOutcome.Released -> "Force stopped. The agent's session was ended."
      StopOutcome.Releasing -> "Turn stopped. The agent is still shutting down."
      StopOutcome.Shared ->
        when (stopped.sharedWith) {
          0 -> "Turn stopped. The agent process kept running because other threads use it."
          1 -> "Turn stopped. The agent process kept running because 1 other thread uses it. Stop that thread to free it."
          else -> "Turn stopped. The agent process kept running because ${stopped.sharedWith} other threads use it. Stop those to free it."
        }
      StopOutcome.Other -> "Turn stopped."
    }

  private fun of(title: String?): String = if (title.isNullOrBlank()) "" else " of" + quoted(title)

  private fun quoted(title: String?): String = if (title.isNullOrBlank()) "" else " “$title”"
}
