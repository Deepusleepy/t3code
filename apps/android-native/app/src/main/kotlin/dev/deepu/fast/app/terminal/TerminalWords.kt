package dev.deepu.fast.app.terminal

import dev.deepu.fast.core.terminal.TerminalStatus

internal object TerminalWords {
  const val Title = "Terminal"
  const val Back = "Back"
  const val Pick = "Switch terminal"
  const val Actions = "Terminal actions"
  const val New = "New terminal"
  const val Reconnect = "Reconnect"
  const val Restart = "Restart"
  const val Close = "Close terminal"
  const val Clear = "Clear"
  const val Jump = "↓  Jump to bottom"
  const val Paste = "Paste"
  const val Input = "Show keyboard"
  const val Unavailable = "Terminal host unavailable"
  const val Failed = "Terminal request failed"
  const val ListFailed = "Couldn’t load terminals"
  const val ReadOnly = "Read only"
  const val Starting = "Starting"
  const val Connected = "Connected"
  const val Reconnecting = "Reconnecting"
  const val Exited = "Exited"
  const val Error = "Error"

  fun status(status: TerminalStatus?, connected: Boolean, error: String?) = when {
    error != null || status == TerminalStatus.Error -> Error
    status == TerminalStatus.Exited || status == TerminalStatus.Closed -> Exited
    connected && status == TerminalStatus.Starting -> Starting
    connected && status == TerminalStatus.Running -> Connected
    else -> Reconnecting
  }
}
