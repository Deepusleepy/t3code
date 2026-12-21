package dev.deepu.fast.app.actions

import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ActionState
import dev.deepu.fast.core.actions.StopOutcome
import dev.deepu.fast.core.actions.ThreadCommand

object ActionWords {
  fun line(action: ActionState): String = line(action.command, action.title, action.phase)

  fun line(command: ThreadCommand, title: String?, phase: ActionPhase): String =
    when (phase) {
      ActionPhase.Sending -> sending(command) + named(command, title) + "…"
      is ActionPhase.Failed -> "Couldn't " + verb(command) + named(command, title) + ". " + reason(command, phase)
      is ActionPhase.Stopped -> stopped(phase)
    }

  fun done(command: ThreadCommand, title: String?): String =
    when (command) {
      ThreadCommand.Archive -> "Archived" + quoted(title)
      ThreadCommand.Unarchive -> "Restored" + quoted(title)
      ThreadCommand.Delete -> "Deleted" + quoted(title)
      is ThreadCommand.Rename -> "Renamed to “${command.title}”"
      is ThreadCommand.ForceStop -> "Force stopped"
      is ThreadCommand.RetrySetup -> "Setting up again"
    }

  private fun sending(command: ThreadCommand): String =
    when (command) {
      ThreadCommand.Archive -> "Archiving"
      ThreadCommand.Unarchive -> "Restoring"
      ThreadCommand.Delete -> "Deleting"
      is ThreadCommand.Rename -> "Renaming"
      is ThreadCommand.ForceStop -> "Force stopping"
      is ThreadCommand.RetrySetup -> "Retrying setup"
    }

  private fun verb(command: ThreadCommand): String =
    when (command) {
      ThreadCommand.Archive -> "archive"
      ThreadCommand.Unarchive -> "restore"
      ThreadCommand.Delete -> "delete"
      is ThreadCommand.Rename -> "rename"
      is ThreadCommand.ForceStop -> "force stop"
      is ThreadCommand.RetrySetup -> "retry setup"
    }

  private fun reason(command: ThreadCommand, failed: ActionPhase.Failed): String =
    when (failed.reason) {
      ActionFailure.Offline -> "The host can't be reached."
      ActionFailure.Refused -> failed.message?.let { if (it.endsWith('.')) it else "$it." } ?: if (command is ThreadCommand.RetrySetup) "The host has no setup to run again here." else "The host said no."
      ActionFailure.Unconfirmed -> "The host didn't answer. The list shows what it has."
      ActionFailure.NotPermitted -> "Pair this device again to do that."
      ActionFailure.Unsupported -> "This host doesn't offer it."
      ActionFailure.Unreadable -> "The host's answer couldn't be read."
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

  private fun named(command: ThreadCommand, title: String?): String = if (command is ThreadCommand.RetrySetup && !title.isNullOrBlank()) " of" + quoted(title) else quoted(title)

  private fun quoted(title: String?): String = if (title.isNullOrBlank()) "" else " “$title”"
}
