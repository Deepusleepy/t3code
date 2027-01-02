package dev.deepu.fast.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.PreferenceSwitch
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.Dot
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt

private val homeDirectory = Regex("""(?i)^(?:[a-z]:)?[/\\](?:users|home)[/\\][^/\\]+(?=[/\\]|$)""")

internal fun String.displayPath() = replaceFirst(homeDirectory, "~")

@Composable
fun SettingsPage(
  title: String,
  subtitle: String?,
  onBack: () -> Unit,
  state: LazyListState = rememberLazyListState(),
  action: (@Composable () -> Unit)? = null,
  content: LazyListScope.() -> Unit,
) {
  val theme = Fast.theme
  Column(Modifier.fillMaxSize().background(settingsCanvas)) {
    val top = SettingsHeader(title = title, subtitle = subtitle, onBack = onBack, action = action, overlay = true)
    LazyColumn(
      Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      state = state,
      contentPadding = PaddingValues(top = top + 12.dp, bottom = theme.space.gutter * 2),
      content = content,
    )
  }
}

fun LazyListScope.section(label: String) = item(key = "section:$label", contentType = "section") {
  Box(Modifier.semantics(mergeDescendants = true) { heading() }) { DividerHeader(label) }
}

@Composable
@NonRestartableComposable
internal fun SettingsCard(
  modifier: Modifier = Modifier,
  header: String?,
  footer: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  SettingsGroupCard(modifier, header, footer, content)
}

@Composable
@NonRestartableComposable
fun Block(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  val theme = Fast.theme
  Column(
    modifier.fillMaxWidth().padding(horizontal = theme.space.gutter, vertical = theme.space.unit * 2),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
    content = content,
  )
}

@Composable
@NonRestartableComposable
internal fun <T> ChoiceRows(
  choices: List<T>,
  selected: T,
  label: (T) -> String,
  leading: (@Composable (T) -> Unit)? = null,
  detail: ((T) -> String)? = null,
  onSelect: (T) -> Unit,
) {
  Column(Modifier.selectableGroup()) {
    choices.forEachIndexed { index, choice ->
      if (index > 0) SettingDivider()
      val checked = choice == selected
      SettingRow(
        label(choice),
        subtitle = detail?.invoke(choice),
        modifier = Modifier.selectable(checked, interactionSource = null, indication = FastPressFeedback.Selection, role = Role.RadioButton) { onSelect(choice) },
        leading = if (leading == null) null else { { leading(choice) } },
        trailing = { if (checked) Icon(Glyphs.Check, Fast.colors.primaryText, Fast.size.icon) },
      )
    }
  }
}

@Composable
@NonRestartableComposable
fun ToneDot(tone: HostTone) {
  val colors = Fast.colors
  val color =
    when (tone) {
      HostTone.Good -> colors.statusEmerald
      HostTone.Busy -> colors.statusSky
      HostTone.Warn -> colors.warningForeground
      HostTone.Bad -> colors.dangerForeground
    }
  Dot(color, Fast.size.iconTiny / 2)
}

@Composable
fun Field(
  state: TextFieldState,
  placeholder: String,
  modifier: Modifier = Modifier,
  keyboard: KeyboardOptions = KeyboardOptions.Default,
  label: String? = null,
  enabled: Boolean = true,
  transform: InputTransformation? = null,
  onKeyboardAction: (() -> Unit)? = null,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.fieldShape
  BasicTextField(
    state = state,
    enabled = enabled,
    inputTransformation = transform,
    onKeyboardAction = onKeyboardAction?.let { act -> KeyboardActionHandler { act() } },
    modifier =
      modifier
        .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
        .fillMaxWidth()
        .background(colors.card, shape)
        .border(theme.size.hairline, colors.border, shape),
    textStyle = theme.composerTextStyle,
    cursorBrush = theme.cursorBrush,
    lineLimits = TextFieldLineLimits.SingleLine,
    keyboardOptions = keyboard,
    decorator = { field ->
      Box(
        Modifier.padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
        contentAlignment = Alignment.CenterStart,
      ) {
        if (state.text.isEmpty()) Txt(placeholder, theme.type.body, colors.placeholder, maxLines = 1)
        field()
      }
    },
  )
}

@Composable
fun ConfirmButton(label: String, confirm: String, onConfirm: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
  var armed by rememberSaveable { mutableStateOf(false) }
  FastButton(
    if (armed) confirm else label,
    ButtonTone.Danger,
    enabled = enabled,
    modifier = modifier,
    onClick = {
      if (armed) {
        armed = false
        onConfirm()
      } else armed = true
    },
  )
}

@Composable
@NonRestartableComposable
internal fun SwitchRow(
  label: String,
  checked: Boolean,
  enabled: Boolean = true,
  subtitle: String? = null,
  change: (Boolean) -> Unit,
) {
  PreferenceSwitch(label, checked, subtitle, enabled, change)
}
