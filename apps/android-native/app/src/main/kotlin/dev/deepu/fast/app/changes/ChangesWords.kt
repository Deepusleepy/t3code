package dev.deepu.fast.app.changes

import dev.deepu.fast.core.changes.*

internal fun Problem.words() = when (this) {
  Problem.Offline -> "Reconnect to load changes."
  Problem.Denied -> "This phone doesn’t have access to these changes."
  Problem.Unsupported -> "This host doesn’t support this view."
  Problem.NotRepository -> "No Git repository was found for this workspace."
  Problem.NoTurn -> "No checkpoint is available for this turn."
  Problem.MissingBase -> "No base branch is available for comparison."
  Problem.Stale -> "The workspace or changes have moved. Refresh to see the latest version."
  Problem.Failed -> "Couldn’t load changes."
}

internal fun Omission.words() = when (this) {
  Omission.Binary -> "Binary file"
  Omission.Truncated -> "Patch cut short. Some lines are missing."
  Omission.Missing -> "Patch unavailable"
  Omission.NoText -> "No text changes"
}

internal fun ChangeFile.label(): String {
  val path = info.path.ifEmpty { "Unknown file" }
  return when {
    info.previousPath != null -> "${info.previousPath} → $path"
    info.changeType == "deleted" || info.changeType == "delete" || patch?.deleted == true -> "$path · Deleted"
    else -> path
  }
}
