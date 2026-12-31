package dev.deepu.fast.app.prompt

import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.deepu.fast.app.ui.FastPress
import dev.deepu.fast.app.ui.FastSwitch
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.core.prompt.PromptSuggestionsSetting

@Composable
fun PromptSuggestionsSettingRow(
  setting: PromptSuggestionsSetting,
  canWrite: Boolean,
  onChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
) {
  val enabled = canWrite && setting.supported
  val toggle: (Boolean) -> Unit = { if (enabled) onChange(it) }
  GroupedRow(
    "Suggest next prompt",
    modifier.toggleable(setting.enabled, interactionSource = null, indication = FastPress,
      enabled = enabled, role = Role.Switch, onValueChange = toggle),
    subtitle = when {
      !setting.supported -> "Unavailable on this host"
      !canWrite -> "Only people with settings access can change this"
      else -> "After each turn"
    },
    trailing = { FastSwitch(setting.enabled, toggle, Modifier.clearAndSetSemantics {}, enabled) },
  )
}
