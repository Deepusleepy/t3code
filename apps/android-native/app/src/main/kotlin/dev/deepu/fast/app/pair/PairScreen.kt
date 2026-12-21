package dev.deepu.fast.app.pair

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.runtime.PairResult
import java.util.UUID
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState

@Composable
fun PairScreen(pairings: Pairings, initialLink: String?, pairImmediately: Boolean, onPaired: () -> Unit, onBack: (() -> Unit)?) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val link = rememberTextFieldState(initialLink.orEmpty())
  var error by rememberSaveable { mutableStateOf<String?>(null) }
  var attempt by rememberSaveable { mutableStateOf<String?>(null) }
  val busy = attempt != null
  val currentPaired by rememberUpdatedState(onPaired)
  LaunchedEffect(attempt) {
    val key = attempt ?: return@LaunchedEffect
    val result = pairings.running(key)?.await()
    pairings.consume(key)
    attempt = null
    when (result) {
      is PairResult.Paired -> currentPaired()
      is PairResult.Failed -> error = result.message
      null -> Unit
    }
  }
  val pair: () -> Unit = {
    val key = UUID.randomUUID().toString()
    error = null
    pairings.start(key, link.text.toString())
    attempt = key
  }
  var autoPairStarted by rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(Unit) {
    if (pairImmediately && !autoPairStarted) {
      autoPairStarted = true
      pair()
    }
  }
  Column(Modifier.fillMaxSize().background(theme.colors.header)) {
    AppBar(title = "Add environment", subtitle = null, onBack = onBack)
    Box(
      Modifier
        .weight(1f)
        .fillMaxWidth()
        .background(colors.screen)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().padding(theme.space.gutter),
        verticalArrangement = Arrangement.spacedBy(theme.space.cardGap * 1.5f),
      ) {
        Txt("Paste a pairing link", type.headlineBold, colors.foreground)
        Txt(
          "On your computer, open T3 Code Settings › Sharing & access. Turn on Network access, then tap Create link under This machine. Paste the link here.",
          type.footnote,
          colors.foregroundMuted,
        )
        val shape = theme.radius.fieldShape
        BasicTextField(
          state = link,
          modifier =
            Modifier
              .fillMaxWidth()
              .background(colors.card, shape)
              .border(theme.size.hairline, colors.border, shape)
              .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
          textStyle = theme.composerTextStyle,
          cursorBrush = theme.cursorBrush,
          lineLimits = TextFieldLineLimits.MultiLine(1, 4),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
          decorator = { field ->
            Box {
              if (link.text.isEmpty()) Txt("http://192.168.1.20:3773/pair#…", type.body, colors.placeholder, maxLines = 1)
              field()
            }
          },
        )
        val message = error
        if (message != null) Txt(message, type.footnote, colors.dangerForeground)
        FastButton(
          if (busy) "Pairing…" else "Pair",
          ButtonTone.Primary,
          enabled = !busy && link.text.isNotBlank(),
          modifier = Modifier.fillMaxWidth(),
          onClick = pair,
        )
      }
    }
  }
}
