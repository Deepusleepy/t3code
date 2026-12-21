package dev.deepu.fast.app.thread

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.app.ui.toned
import dev.deepu.fast.core.domain.TextCuts
import dev.deepu.fast.core.evidence.TextLines

/** Text opened full screen to read whole, select from and copy. */
@Immutable
class Reading(val title: String, val note: String?, val lines: TextLines, val mono: Boolean, val fromEnd: Boolean = false, val sensitive: Boolean = false)

@Composable
fun Reader(reading: Reading, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val context = LocalContext.current
  val style = if (reading.mono) theme.type.captionMono else theme.type.body
  val ends = remember(reading) { TextCuts.ends(reading.lines.text) }
  val list = rememberLazyListState(if (reading.fromEnd) ends.lastIndex.coerceAtLeast(0) else 0, if (reading.fromEnd) Int.MAX_VALUE / 2 else 0)
  val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  BackHandler(onBack = onClose)
  Column(Modifier.fillMaxSize().background(colors.screen).tap {}) {
    AppBar(reading.title, reading.note, onBack = onClose) {
      IconButton(Glyphs.Copy, "Copy all", onClick = { copyToClipboard(context, reading.lines.text, reading.sensitive) })
    }
    SelectionContainer(Modifier.weight(1f)) {
      LazyColumn(
        Modifier.fillMaxSize(),
        list,
        contentPadding = PaddingValues(start = theme.space.gutter, end = theme.space.gutter, top = theme.space.feedTop, bottom = theme.space.feedBottom + bottom),
      ) {
        items(ends.size, key = { it }) { run ->
          val text = remember(reading, run, colors) { reading.lines.toned(if (run == 0) 0 else ends[run - 1], ends[run], colors) }
          RunText(text, style)
        }
      }
    }
  }
}

/** Keeps the line break a run ends on in the text, so a selection across runs copies it, without drawing the empty line after it. */
@Composable
private fun RunText(text: AnnotatedString, style: TextStyle) {
  val color = Fast.colors.foreground
  val drawn = remember { arrayOfNulls<TextLayoutResult>(1) }
  BasicText(
    text,
    Modifier.fillMaxWidth().layout { measurable, constraints ->
      val placeable = measurable.measure(constraints)
      val result = drawn[0]
      val height = if (result != null && result.lineCount > 1 && text.endsWith('\n')) result.getLineTop(result.lineCount - 1).toInt() else placeable.height
      layout(placeable.width, height) { placeable.place(0, 0) }
    },
    style = style,
    color = { color },
    onTextLayout = { drawn[0] = it },
  )
}
