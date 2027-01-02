package dev.deepu.fast.app.files

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.core.files.Matches
import dev.deepu.fast.core.files.SourceColors
import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.files.SourceText
import kotlin.math.floor
import kotlinx.coroutines.flow.collectLatest

/** Rows a list item holds. Enough that few items cover a screen, few enough that one is made well inside a frame. */
private const val PAGE_ROWS = 24
private const val SPOKEN_CHARS = 4_000
private const val EDGE_ROWS_A_SECOND = 40f
internal const val NEVER = -1
private val CODE_PAD = 10.dp
private val GUTTER_PAD = 8.dp
private val HANDLE = 8.dp
private val HANDLE_REACH = 24.dp
private val EDGE = 56.dp

internal sealed interface Selected {
  /** Whole lines, from where the first touch was to where the last one is. */
  data class Lines(val anchor: Int, val head: Int) : Selected {
    fun tapped(line: Int): Lines? = when {
      anchor != head -> Lines(line, line)
      anchor == line -> null
      else -> Lines(anchor, line)
    }

    val first: Int
      get() = minOf(anchor, head)

    val last: Int
      get() = maxOf(anchor, head)
  }

  data class Characters(val start: Int, val end: Int) : Selected
}

internal fun Selected.lines(source: SourceText): IntRange =
  when (this) {
    is Selected.Lines -> first..last
    is Selected.Characters -> source.lineAt(start)..source.lineAt(end - 1)
  }

internal fun Selected.text(source: SourceText): String =
  when (this) {
    is Selected.Lines -> source.lines(first, last)
    is Selected.Characters -> source.text.substring(start, end)
  }

/** What is known and marked about one version of a file. It outlives a change of wrapping. */
@Stable
internal class Marks(val source: SourceText) {
  var colors by mutableStateOf(SourceColors.NONE)
  var selected by mutableStateOf<Selected?>(null)
  var matches by mutableStateOf(Matches.NONE)
  var match by mutableIntStateOf(NEVER)

  /** Official behavior: one line, then a second that makes a range, then a fresh start. */
  fun tapped(line: Int) {
    selected =
      when (val now = selected) {
        null -> Selected.Lines(line, line)
        is Selected.Characters -> null
        is Selected.Lines -> now.tapped(line)
      }
  }
}

/** [rows] on a screen: where each one is, and what is under a finger. */
@Stable
internal class SourceLayout(val marks: Marks, val rows: SourceRows, val painter: SourcePainter, density: Density, private val list: LazyListState) {
  private val codePad = with(density) { CODE_PAD.toPx() }
  private val gutterPad = with(density) { GUTTER_PAD.toPx() }
  val gutter: Float = gutterOf(rows.source, painter, density)
  val codeStart: Float = gutter + codePad
  val numberEnd: Float = gutter - gutterPad
  val pages: Int = (rows.count + PAGE_ROWS - 1) / PAGE_ROWS
  var width by mutableIntStateOf(0)
  var height by mutableIntStateOf(0)

  /** How far the code is moved to the left. */
  var sideways by mutableFloatStateOf(0f)

  private val top: Int
    get() = list.firstVisibleItemIndex * PAGE_ROWS * painter.rowHeight + list.firstVisibleItemScrollOffset

  private val inset get() = list.layoutInfo.beforeContentPadding

  val topRow: Int
    get() = (top / painter.rowHeight).coerceIn(0, rows.count - 1)

  /** The cells worth drawing: what shows, and half a screen to each side so that a sideways drag rarely draws again. */
  val cells: IntRange by derivedStateOf {
    if (width == 0) return@derivedStateOf 0..FIRST_CELLS
    val half = maxOf(1, (width / painter.cell / 2).toInt())
    val step = (sideways / painter.cell / half).toInt()
    maxOf(0, (step - 1) * half)..(step + 4) * half
  }

  fun slide(by: Float): Float {
    val widest = if (rows.columns != null) 0f else maxOf(0f, codeStart + rows.source.widest * painter.cell + codePad - width)
    val next = (sideways + by).coerceIn(0f, widest)
    return (next - sideways).also { sideways = next }
  }

  fun rowAt(y: Float): Int = floor((top + y - inset) / painter.rowHeight).toInt().coerceIn(0, rows.count - 1)

  fun lineAt(y: Float): Int = rows.line(rowAt(y))

  fun offsetAt(at: Offset): Int {
    val row = rowAt(at.y)
    return rows.offsetAt(row, maxOf(0, ((at.x - codeStart + sideways) / painter.cell).toInt()))
  }

  /** Whether [at] is on the selection's start (true) or end (false), or on neither. */
  fun handleAt(at: Offset, reach: Float): Boolean? {
    val chosen = marks.selected as? Selected.Characters ?: return null
    fun near(row: Int, offset: Int): Boolean {
      val x = codeStart - sideways + rows.cellOf(row, offset) * painter.cell
      val y = (row + 1) * painter.rowHeight - top + inset + reach / 3
      return at.x in x - reach..x + reach && at.y in y - reach * 2 / 3..y + reach
    }
    return if (near(rows.rowAt(chosen.end - 1), chosen.end)) false else if (near(rows.rowAt(chosen.start), chosen.start)) true else null
  }

  fun wordAt(offset: Int): Selected.Characters? {
    val text = rows.source.text
    if (offset >= text.length || text[offset].isWhitespace()) return null
    if (!text[offset].isWordPart()) return Selected.Characters(offset, offset + 1)
    var start = offset
    var end = offset + 1
    while (start > 0 && text[start - 1].isWordPart()) start--
    while (end < text.length && text[end].isWordPart()) end++
    return Selected.Characters(start, end)
  }

  /** The offset past the character at [offset], or the text's end. */
  fun after(offset: Int): Int {
    val text = rows.source.text
    return minOf(text.length, if (offset < text.length && text[offset].isHighSurrogate()) offset + 2 else offset + 1)
  }

  /** What stands between a handle that stays at [fixed] and one that is at [moving]: at least one character, and never past the text. */
  fun between(fixed: Int, moving: Int): Selected.Characters {
    if (moving < fixed) return Selected.Characters(moving, fixed)
    val text = rows.source.text
    if (fixed < text.length) return Selected.Characters(fixed, maxOf(moving, after(fixed)))
    return Selected.Characters(if (text.length > 1 && text.last().isLowSurrogate()) text.length - 2 else text.length - 1, text.length)
  }

  /** Brings [row] a third of the way down the screen. */
  fun show(row: Int) {
    val (page, offset) = placeOf(row, painter, (height - inset).coerceAtLeast(0))
    list.requestScrollToItem(page, offset)
  }

  /** Brings the characters from [start] to [end] on screen, and moves nothing when they already are. */
  fun reveal(start: Int, end: Int) {
    val row = rows.rowAt(start)
    val y = row * painter.rowHeight - top
    if (y < painter.rowHeight || y > height - inset - painter.rowHeight * 3) show(row)
    val left = rows.cellOf(row, start) * painter.cell
    val right = left + (end - start) * painter.cell
    val room = width - codeStart - codePad
    if (left < sideways || right > sideways + room) slide(maxOf(0f, right - room * 2 / 3) - sideways)
  }

  companion object {
    private const val FIRST_CELLS = 160

    fun gutterOf(source: SourceText, painter: SourcePainter, density: Density): Float =
      maxOf(2, source.lineCount.toString().length) * painter.cell + with(density) { GUTTER_PAD.toPx() } * 2

    fun columnsIn(width: Int, source: SourceText, painter: SourcePainter, density: Density): Int =
      maxOf(8, ((width - gutterOf(source, painter, density) - with(density) { CODE_PAD.toPx() } * 2) / painter.cell).toInt())

    fun placeOf(row: Int, painter: SourcePainter, height: Int): Pair<Int, Int> {
      val first = maxOf(0, row - height / painter.rowHeight / 3)
      return first / PAGE_ROWS to first % PAGE_ROWS * painter.rowHeight
    }
  }
}

private fun Char.isWordPart(): Boolean = isLetterOrDigit() || this == '_' || this == '$' || isSurrogate()

private class Drag(at: Offset, val extend: (Offset) -> Unit) {
  var at by mutableStateOf(at)
}

/** The file itself. Only the pages on screen exist, and moving them draws nothing again. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceView(layout: SourceLayout, list: LazyListState, pointed: IntRange?, bottom: Dp, onTouched: () -> Unit, modifier: Modifier = Modifier, top: Dp = 0.dp) {
  val density = LocalDensity.current
  val haptics = LocalHapticFeedback.current
  val sliding = rememberScrollableState { layout.slide(-it).let { moved -> -moved } }
  val touched by rememberUpdatedState(onTouched)
  var drag by remember(layout) { mutableStateOf<Drag?>(null) }
  drag?.let { active ->
    LaunchedEffect(active) {
      val edge = with(density) { EDGE.toPx() }
      snapshotFlow {
          val y = active.at.y
          if (y < edge + list.layoutInfo.beforeContentPadding) (y - edge - list.layoutInfo.beforeContentPadding) / edge else if (y > layout.height - edge) (y - layout.height + edge) / edge else 0f
        }
        .collectLatest { push ->
          if (push == 0f) return@collectLatest
          var last = withFrameNanos { it }
          while (true) {
            val now = withFrameNanos { it }
            list.scrollBy(push.coerceIn(-2f, 2f) * EDGE_ROWS_A_SECOND * layout.painter.rowHeight * (now - last) / 1e9f)
            last = now
            active.extend(active.at)
          }
        }
    }
  }
  Box(
    modifier
      .clipToBounds()
      .onSizeChanged {
        layout.width = it.width
        layout.height = it.height
        layout.slide(0f)
      }
      .scrollable(sliding, Orientation.Horizontal, enabled = layout.rows.columns == null)
      .pointerInput(layout) {
        val reach = HANDLE_REACH.toPx()
        awaitEachGesture {
          val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
          if (list.isScrollInProgress || sliding.isScrollInProgress) return@awaitEachGesture
          val marks = layout.marks
          suspend fun AwaitPointerEventScope.follow(extend: (Offset) -> Unit) {
            val active = Drag(down.position, extend)
            drag = active
            try {
              dragged(down.id) { at ->
                active.at = at
                extend(at)
              }
            } finally {
              if (drag === active) drag = null
            }
          }
          val handle = layout.handleAt(down.position, reach)
          if (handle != null) {
            down.consume()
            val chosen = marks.selected as Selected.Characters
            val fixed = if (handle) chosen.end else chosen.start
            follow { at -> marks.selected = layout.between(fixed, layout.offsetAt(at.copy(y = at.y - layout.painter.rowHeight))) }
            return@awaitEachGesture
          }
          if (down.position.x < layout.gutter) {
            down.consume()
            val line = layout.lineAt(down.position.y)
            var moved = false
            follow { at ->
              val head = layout.lineAt(at.y)
              if (moved || head != line) {
                moved = true
                marks.selected = Selected.Lines(line, head)
              }
            }
            if (!moved) marks.tapped(line)
            touched()
            return@awaitEachGesture
          }
          when (awaitRelease(down.id, down.position, viewConfiguration.touchSlop, viewConfiguration.longPressTimeoutMillis)) {
            Touch.Tap -> {
              marks.tapped(layout.lineAt(down.position.y))
              touched()
            }
            Touch.Moved -> Unit
            Touch.Held -> {
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              touched()
              val word = layout.wordAt(layout.offsetAt(down.position))
              if (word == null) {
                val line = layout.lineAt(down.position.y)
                marks.selected = Selected.Lines(line, line)
                follow { at -> marks.selected = Selected.Lines(line, layout.lineAt(at.y)) }
              } else {
                marks.selected = word
                follow { at ->
                  val offset = layout.offsetAt(at)
                  marks.selected = Selected.Characters(minOf(word.start, offset), maxOf(word.end, layout.after(offset)))
                }
              }
            }
          }
        }
      }
  ) {
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(top = top, bottom = bottom)) {
      items(layout.pages, key = { it }, contentType = { 0 }) { page -> SourcePage(layout, page, pointed) }
    }
  }
}

private enum class Touch { Tap, Moved, Held }

private suspend fun AwaitPointerEventScope.awaitRelease(id: PointerId, from: Offset, slop: Float, heldMs: Long): Touch {
  var touch: Touch? = null
  withTimeoutOrNull(heldMs) {
    while (touch == null) {
      val event = awaitPointerEvent(PointerEventPass.Initial)
      val change = event.changes.firstOrNull { it.id == id }
      if (change == null || event.changes.size > 1 || (change.position - from).getDistance() > slop) touch = Touch.Moved
      else if (!change.pressed) touch = Touch.Tap
    }
  }
  return touch ?: Touch.Held
}

/** Follows [id] until it lifts, and keeps the lists under it still. */
private suspend fun AwaitPointerEventScope.dragged(id: PointerId, onMove: (Offset) -> Unit) {
  while (true) {
    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == id } ?: return
    change.consume()
    if (!change.pressed) return
    if (change.position != change.previousPosition) onMove(change.position)
  }
}

@Composable
@NonRestartableComposable
private fun SourcePage(layout: SourceLayout, page: Int, pointed: IntRange?) {
  val colors = Fast.colors
  val rows = layout.rows
  val first = page * PAGE_ROWS
  val last = minOf(first + PAGE_ROWS, rows.count) - 1
  val density = LocalDensity.current
  val rowHeight = layout.painter.rowHeight
  Box(
    Modifier
      .fillMaxWidth()
      .height(with(density) { ((last - first + 1) * rowHeight).toDp() })
      .semantics { text = AnnotatedString(rows.source.text.substring(rows.start(first), minOf(rows.end(last), rows.start(first) + SPOKEN_CHARS))) }
      .drawBehind { bands(layout, first, last, pointed, colors) }
  ) {
    Spacer(Modifier.fillMaxSize().graphicsLayer { translationX = -layout.sideways }.drawBehind { code(layout, first, last, colors) })
    Spacer(Modifier.width(with(density) { layout.gutter.toDp() }).fillMaxHeight().drawBehind { numbers(layout, first, last, pointed, colors) })
  }
}

/** The lines that are chosen or pointed at, across the whole width however far the code is moved. */
private fun DrawScope.bands(layout: SourceLayout, first: Int, last: Int, pointed: IntRange?, colors: FastColors) {
  pointed?.let { band(layout, first, last, it, colors.selection.copy(alpha = colors.selection.alpha / 2)) }
  (layout.marks.selected as? Selected.Lines)?.let { band(layout, first, last, it.first..it.last, colors.selection) }
}

private fun DrawScope.band(layout: SourceLayout, first: Int, last: Int, lines: IntRange, color: Color) {
  val rows = layout.rows
  val height = layout.painter.rowHeight.toFloat()
  if (rows.line(last) < lines.first || rows.line(first) > lines.last) return
  val from = maxOf(first, rows.row(lines.first.coerceAtMost(rows.source.lineCount - 1)))
  val to = if (lines.last + 1 < rows.source.lineCount) minOf(last, rows.row(lines.last + 1) - 1) else last
  drawRect(color, Offset(0f, (from - first) * height), Size(size.width, (to - from + 1) * height))
}

private fun DrawScope.code(layout: SourceLayout, first: Int, last: Int, colors: FastColors) {
  val marks = layout.marks
  val rows = layout.rows
  val painter = layout.painter
  val height = painter.rowHeight.toFloat()
  val cells = layout.cells
  fun span(row: Int, left: Int, right: Int, color: Color) =
    drawRect(color, Offset(layout.codeStart + left * painter.cell, (row - first) * height), Size((right - left) * painter.cell, height))
  val matches = marks.matches
  if (matches.count > 0) {
    val found = colors.statusAmber.copy(alpha = 0.25f)
    val current = colors.statusAmber.copy(alpha = 0.6f)
    for (row in first..last) rows.eachMatch(matches, row, cells) { index, left, right -> span(row, left, right, if (index == marks.match) current else found) }
  }
  val chosen = marks.selected as? Selected.Characters
  if (chosen != null) {
    for (row in maxOf(first, rows.rowAt(chosen.start))..minOf(last, rows.rowAt(chosen.end - 1))) {
      span(row, rows.cellOf(row, maxOf(rows.start(row), chosen.start)), rows.cellOf(row, maxOf(rows.start(row), minOf(rows.end(row), chosen.end))), colors.selection)
    }
  }
  drawIntoCanvas { canvas ->
    val native = canvas.nativeCanvas
    val known = marks.colors
    native.save()
    native.translate(layout.codeStart, 0f)
    for (row in first..last) painter.row(native, rows, row, (row - first) * height, cells.first, cells.last, known)
    native.restore()
  }
  if (chosen != null) {
    handle(layout, first, last, rows.rowAt(chosen.start), chosen.start, isStart = true, colors.primary)
    handle(layout, first, last, rows.rowAt(chosen.end - 1), chosen.end, isStart = false, colors.primary)
  }
}

private fun DrawScope.handle(layout: SourceLayout, first: Int, last: Int, row: Int, offset: Int, isStart: Boolean, color: Color) {
  if (row !in first..last) return
  val radius = HANDLE.toPx()
  val x = layout.codeStart + layout.rows.cellOf(row, offset) * layout.painter.cell
  val y = ((row - first + 1) * layout.painter.rowHeight).toFloat()
  drawCircle(color, radius, Offset(if (isStart) x - radius else x + radius, y + radius))
  drawRect(color, Offset(if (isStart) x - radius else x, y), Size(radius, radius))
}

private fun DrawScope.numbers(layout: SourceLayout, first: Int, last: Int, pointed: IntRange?, colors: FastColors) {
  drawRect(colors.screen)
  bands(layout, first, last, pointed, colors)
  val rows = layout.rows
  val height = layout.painter.rowHeight.toFloat()
  drawIntoCanvas { canvas ->
    for (row in first..last) {
      val line = rows.line(row)
      if (rows.start(row) == rows.source.start(line)) layout.painter.number(canvas.nativeCanvas, line + 1, layout.numberEnd, (row - first) * height)
    }
  }
}
