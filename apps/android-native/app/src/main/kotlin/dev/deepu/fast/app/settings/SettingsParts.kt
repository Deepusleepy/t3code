package dev.deepu.fast.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.Dot
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap

@Composable
fun SettingsPage(title: String, subtitle: String?, onBack: () -> Unit, content: LazyListScope.() -> Unit) {
  val theme = Fast.theme
  Column(Modifier.fillMaxSize().background(theme.colors.header)) {
    AppBar(title = title, subtitle = subtitle, onBack = onBack)
    LazyColumn(
      Modifier.weight(1f).fillMaxWidth().background(theme.colors.screen).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      contentPadding = PaddingValues(bottom = theme.space.gutter * 2),
      content = content,
    )
  }
}

fun LazyListScope.section(label: String) = item(key = "section:$label", contentType = "section") { DividerHeader(label) }

@Composable
fun Block(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  val theme = Fast.theme
  Column(
    modifier.fillMaxWidth().padding(horizontal = theme.space.gutter, vertical = theme.space.unit * 2),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
    content = content,
  )
}

@Composable
fun SettingRow(title: String, detail: String?, onClick: (() -> Unit)?, leading: (@Composable () -> Unit)? = null, detailColor: Color = Fast.colors.foregroundMuted) {
  val theme = Fast.theme
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = theme.size.touch)
      .then(if (onClick != null) Modifier.tap(onClick = onClick) else Modifier)
      .padding(horizontal = theme.space.gutter, vertical = theme.space.unit * 2.5f),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    if (leading != null) leading()
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
      Txt(title, theme.type.bodyMedium, theme.colors.foreground, maxLines = 1)
      if (detail != null) Txt(detail, theme.type.footnote, detailColor, maxLines = 3)
    }
    if (onClick != null) Icon(Glyphs.ChevronRight, theme.colors.iconMuted, theme.size.iconSmall)
  }
}

@Composable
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
        .border(theme.size.hairline, colors.border, shape)
        .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
    textStyle = theme.composerTextStyle,
    cursorBrush = theme.cursorBrush,
    lineLimits = TextFieldLineLimits.SingleLine,
    keyboardOptions = keyboard,
    decorator = { field ->
      Box {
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
