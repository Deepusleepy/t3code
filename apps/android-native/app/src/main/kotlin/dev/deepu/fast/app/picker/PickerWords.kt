package dev.deepu.fast.app.picker

import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.picker.SwitchIssue
import dev.deepu.fast.core.picker.SwitchResult

internal object PickerWords {
  const val MODEL = "Model"
  const val FAVORITES = "Favorites"
  const val EFFORT = "Effort"
  const val PERMISSIONS = "Permissions"
  const val OPTIONS = "Options"
  const val CANCEL = "Cancel"
  const val PENDING = "Pending"
  const val CHECKING = "Checking permissions…"
  const val SAME_PROVIDER = "Switch providers after this run."
  const val LEGACY = "Legacy"
  const val SEARCH = "Search models"
  const val CLEAR = "Clear search"
  const val NO_RESULTS = "No matching models."
  const val NEXT_TURN = "Changes apply to the next turn."
  const val EMPTY = "Star a model to see it here."
  const val NONE = "No models available."
  const val NO_MODES = "No permissions available here."
  const val LOADING = "Checking models…"
  const val WAITING = "Waiting for the host to confirm. Reconnect if this continues."
  const val CHANGED = "Settings changed elsewhere. Review the current selection."
  const val DISCONNECTED = "Connection changed. Check the selection when reconnected."
  const val REFRESH = "Refresh models"
  const val CLOSE = "Close model picker"
  const val DEFAULT = "Default"
  const val UNSUPPORTED = "This host doesn’t support that change."
  const val DENIED = "This device doesn’t have permission to make that change."
  const val REFUSED = "The host refused. Try again when the run finishes."
  const val BUSY = "Wait for the current run to finish before switching providers."
  const val UNAVAILABLE = "Provider unavailable"
  const val CHECK = "Check permissions"
  const val SAVING = "Waiting for the host…"

  fun winner(name: String?, mode: RuntimeMode) = "Now using ${name ?: MODEL} · ${access(mode)}. Refresh to review."

  fun folderRestriction(reason: String) =
    if (reason.isBlank()) "Couldn’t verify permissions for this folder. Check permissions and try again."
    else "$reason Choose permissions for this folder before starting."

  fun access(mode: RuntimeMode) = if (mode == RuntimeMode.Unknown) CHECK else Words.access(mode)

  fun star(title: String, favorite: Boolean) = if (favorite) "Remove $title from favorites" else "Add $title to favorites"

  fun failure(answer: ToolResult<*>) = when (answer) {
    ToolResult.Unsupported -> UNSUPPORTED
    ToolResult.Denied -> DENIED
    ToolResult.Stale, ToolResult.Disconnected -> DISCONNECTED
    is ToolResult.Refused -> answer.message ?: REFUSED
    else -> "Couldn’t confirm with the host. Try again."
  }

  fun issue(result: SwitchResult): String? {
    val reason = when (result.issue) {
      null -> return null
      SwitchIssue.Busy -> BUSY
      SwitchIssue.Outgoing -> "Wait for the pending message to send or discard it, then try again."
      SwitchIssue.Changed -> CHANGED
      SwitchIssue.Denied -> DENIED
      SwitchIssue.Refused -> REFUSED
      SwitchIssue.Disconnected -> DISCONNECTED
      SwitchIssue.Unsupported -> UNSUPPORTED
      SwitchIssue.Unconfirmed -> WAITING
    }
    return if (result.modelApplied) "Model confirmed. Permissions weren’t confirmed. $reason" else reason
  }
}
