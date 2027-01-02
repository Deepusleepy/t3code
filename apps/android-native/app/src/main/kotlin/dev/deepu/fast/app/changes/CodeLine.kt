package dev.deepu.fast.app.changes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.files.Selected
import dev.deepu.fast.app.files.SourcePainter
import dev.deepu.fast.app.files.TopNote
import dev.deepu.fast.app.settings.Field
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.changes.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class Selection(val entry: Entry, val patch: Patch, val hunk: Hunk, val side: Side, val lines: Selected.Lines) {
  val range = lines.first..lines.last
}

internal fun Selection?.tapped(entry: Entry, patch: Patch, hunk: Hunk, side: Side, number: Int): Selection? {
  val lines = if (this?.patch === patch && this.hunk === hunk && this.side == side) lines.tapped(number) ?: return null else Selected.Lines(number, number)
  return Selection(entry, patch, hunk, side, lines)
}

@Composable
internal fun rememberPainter(): SourcePainter {
  val theme = Fast.theme
  val density = LocalDensity.current
  return remember(theme, density) { SourcePainter(theme, density, diff = true) }
}

@Composable
internal fun CodeLine(painter: SourcePainter, entry: Entry, patch: Patch, hunk: Hunk, line: PatchLine, selection: Selection?, choose: (Side, Int) -> Unit) {
  val colors = Fast.colors
  val chosen = selection?.takeIf { it.patch === patch && it.hunk === hunk }
  val side = chosen?.side?.takeIf { line.number(it) != null } ?: if (line.new != null) Side.New else Side.Old
  val number = checkNotNull(line.number(side))
  val selected = chosen?.side == side && number in chosen.range
  val fill = when {
    selected -> colors.selection
    line.old == null -> colors.statusEmerald.copy(alpha = 0.09f)
    line.new == null -> colors.statusRose.copy(alpha = 0.09f)
    else -> Color.Transparent
  }
  val density = LocalDensity.current
  val baseMono = Fast.type.captionMono
  val numberStyle = remember(baseMono) { baseMono.copy(fontSize = 13.sp, letterSpacing = 0.sp) }
  val signStyle = remember(baseMono) { baseMono.copy(letterSpacing = 0.sp) }
  if (entry.wordDiffsPatch !== patch && entry.wordDiffsStarted !== patch) {
    LaunchedEffect(entry, patch) {
      if (entry.wordDiffsPatch !== patch && entry.wordDiffsStarted !== patch) {
        entry.wordDiffsStarted = patch
        try {
          val computed = withContext(Dispatchers.Default) { computeWordDiffs(patch) }
          if (entry.wordDiffsStarted === patch) {
            entry.wordDiffs = computed
            entry.wordDiffsPatch = patch
          }
        } finally {
          if (entry.wordDiffsPatch !== patch && entry.wordDiffsStarted === patch) entry.wordDiffsStarted = null
        }
      }
    }
  }
  val highlights = entry.wordDiffs[line.index].orEmpty()
  val highlight = (if (line.old == null) colors.statusEmerald else colors.statusRose).copy(alpha = .23f)
  val sign = if (line.old == null) "+" else if (line.new == null) "−" else " "
  Row(Modifier.fillMaxWidth().background(fill).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.widthIn(min = 40.dp).heightIn(min = 44.dp).fastClickable(Press.Row) { choose(side, number) }
      .semantics { contentDescription = "$side line $number" }, contentAlignment = Alignment.Center) {
      Txt(number.toString(), numberStyle, colors.foregroundMuted)
    }
    Txt(sign, signStyle, if (line.old == null) colors.statusDone else colors.statusRose, Modifier.padding(end = Fast.space.unit))
    var width by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollableState { delta ->
      val before = entry.offset
      entry.offset = (before - delta).coerceIn(0f, (patch.source.widest * painter.cell - width).coerceAtLeast(0f))
      before - entry.offset
    }
    Box(
      Modifier.weight(1f).height(maxOf(44.dp, with(density) { painter.rowHeight.toDp() })).clipToBounds()
        .onSizeChanged { width = it.width }.scrollable(scroll, Orientation.Horizontal).fastClickable(Press.Row) { choose(side, number) }
        .semantics { contentDescription = "$side $number $sign ${patch.source.lines(line.index, line.index)}" }
        .drawBehind {
          val offset = entry.offset
          val top = (size.height - painter.rowHeight) / 2
          for (range in highlights) {
            drawRect(highlight, androidx.compose.ui.geometry.Offset(range.first * painter.cell - offset, top),
              androidx.compose.ui.geometry.Size((range.last + 1 - range.first) * painter.cell, painter.rowHeight.toFloat()))
          }
          drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.translate(-offset, 0f)
            painter.row(canvas, patch.rows, line.index, (size.height - painter.rowHeight) / 2, (offset / painter.cell).toInt(),
              ((offset + size.width) / painter.cell).toInt() + 1, entry.colors)
            canvas.restore()
          }
        },
    )
  }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun QuoteBar(changes: Changes, review: Review, chosen: Selection, clear: () -> Unit, append: (String) -> Boolean) {
  val scope = rememberCoroutineScope()
  val comment = remember { TextFieldState() }
  var writing by remember { mutableStateOf(false) }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  BackHandler(onBack = clear)
  Column(Modifier.fillMaxWidth().background(Fast.colors.groupedCard).padding(horizontal = Fast.space.unit * 2)) {
    error?.let { TopNote(it) }
    if (writing) Field(comment, "Add a comment", label = "Comment", enabled = !busy)
    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically) {
      val range = chosen.range
      val label = if (range.first == range.last) range.first.toString() else "${range.first}–${range.last}"
      Txt("${chosen.side} $label", Fast.type.footnote, Fast.colors.foreground, Modifier.padding(horizontal = Fast.space.unit * 2))
      Action("Clear", !busy, clear)
      if (!writing) Action("Comment", !busy) { writing = true }
      Action(if (busy) "Checking…" else "Quote", !busy) {
        if (busy) return@Action
        val entry = chosen.entry
        val quote = chosen.patch.quote(entry.repo, chosen.hunk, chosen.side, range, review.scope, comment.text.toString())
        if (quote == null) {
          error = "Select fewer lines or shorten your comment. Quotes can contain up to 32,000 characters."
          return@Action
        }
        busy = true
        error = null
        scope.launch {
          val problem = changes.revalidate(review, entry.repo, entry.file, chosen.patch)
          if (problem == null && append(quote)) clear()
          else error = (problem ?: Problem.Stale).words()
          busy = false
        }
      }
    }
  }
}
