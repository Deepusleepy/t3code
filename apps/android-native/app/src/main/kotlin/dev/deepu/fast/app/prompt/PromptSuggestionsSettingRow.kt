package dev.deepu.fast.app.prompt

import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.deepu.fast.app.ui.FastPress
import dev.deepu.fast.app.ui.FastSwitch
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.core.prompt.PromptSuggestionsState

@Composable
@NonRestartableComposable
fun PromptSuggestionsSettingRow(
  setting: PromptSuggestionsState,
  onChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
) {
  val enabled = setting is PromptSuggestionsState.Ready && !setting.saving
  val toggle: (Boolean) -> Unit = { if (enabled) onChange(it) }
  GroupedRow(
    "Suggest next prompt",
    modifier.toggleable(setting.enabled, interactionSource = null, indication = FastPress,
      enabled = enabled, role = Role.Switch, onValueChange = toggle),
    subtitle = when (setting) {
      PromptSuggestionsState.Loading -> "Loading…"
      PromptSuggestionsState.Offline -> "Host disconnected"
      PromptSuggestionsState.Unsupported -> "Unavailable on this host"
      is PromptSuggestionsState.ReadOnly -> "Only people with settings access can change this"
      is PromptSuggestionsState.Ready -> when {
        setting.saving -> "Saving…"
        setting.failed -> "Couldn’t save. Tap to retry."
        else -> "After each turn"
      }
    },
    trailing = { FastSwitch(setting.enabled, toggle, Modifier.clearAndSetSemantics {}, enabled) },
  )
}
