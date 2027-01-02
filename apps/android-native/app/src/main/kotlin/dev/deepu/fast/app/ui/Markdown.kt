package dev.deepu.fast.app.ui

import android.os.SystemClock
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.MultiParagraphIntrinsics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.files.FileLinkText
import dev.deepu.fast.app.files.LocalFileLinks
import dev.deepu.fast.app.files.addFileCode
import dev.deepu.fast.app.files.addFileUrl
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.MdPalette
import dev.deepu.fast.app.theme.SyntaxColors
import dev.deepu.fast.core.files.FileLinks
import dev.deepu.fast.core.markdown.CodeSpan
import dev.deepu.fast.core.markdown.InlineStyle
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.MdImage
import dev.deepu.fast.core.markdown.MdInline
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.markdown.MdQuote
import dev.deepu.fast.core.markdown.MdRule
import dev.deepu.fast.core.markdown.MdTable
import dev.deepu.fast.core.present.PieceKind
import dev.deepu.fast.core.present.ReplyPiece
import dev.deepu.fast.core.present.ReplyPieces
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlinx.coroutines.delay

fun MdInline.toAnnotated(palette: MdPalette, opensFiles: Boolean = false): AnnotatedString {
  if (spans.isEmpty()) return AnnotatedString(text)
  val builder = AnnotatedString.Builder(text.length)
  builder.append(text)
  val textLen = text.length
  for (index in spans.indices) {
    val span = spans[index]
    val start = span.start.coerceIn(0, textLen)
    val end = span.end.coerceIn(start, textLen)
    when (span.style) {
      InlineStyle.Bold -> builder.addStyle(palette.boldSpan, start, end)
      InlineStyle.Italic -> builder.addStyle(palette.italicSpan, start, end)
      InlineStyle.Strike -> builder.addStyle(palette.strikeSpan, start, end)
      InlineStyle.Code -> {
        builder.addStyle(palette.codeSpan, start, end)
        val code = if (opensFiles) text.substring(start, end) else ""
        if (FileLinks.ofCode(code) != null && !isLinked(start, end)) {
          builder.addStyle(palette.linkSpan, start, end)
          builder.addFileCode(code, start, end)
        }
      }
      InlineStyle.Link -> {
        val url = span.url
        if (url != null && !(opensFiles && FileLinks.ofUrl(url) != null)) {
          builder.addLink(LinkAnnotation.Url(url, palette.linkStyles), start, end)
        } else {
          builder.addStyle(palette.linkSpan, start, end)
          if (url != null) builder.addFileUrl(url, start, end)
        }
      }
    }
  }
  return builder.toAnnotatedString()
}

private fun MdInline.isLinked(start: Int, end: Int): Boolean = spans.any { it.style == InlineStyle.Link && it.start <= start && it.end >= end }

@Composable
@NonRestartableComposable
fun MarkdownBlocks(blocks: List<MdBlock>, palette: MdPalette, modifier: Modifier = Modifier, unfinishedLine: Boolean = false) {
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Fast.space.blockGap)) {
    blocks.forEachIndexed { index, block -> MarkdownBlock(block, palette, unfinishedLine = unfinishedLine && index == blocks.lastIndex) }
  }
}

@Composable
fun MarkdownBlock(block: MdBlock, palette: MdPalette, cut: CutBlock? = null, unfinishedLine: Boolean = false) {
  when (block) {
    is MdParagraph -> InlineText(block.text, palette, Fast.type.body)
    is MdHeading -> Heading(block, palette)
    is MdCode -> CodeBlock(block, palette, sideways = cut?.sideways ?: rememberScrollState())
    is MdList -> MdListView(block, palette, unfinishedLine)
    is MdQuote -> Quote(block, palette, unfinishedLine)
    is MdTable -> Table(block.completedRows(unfinishedLine), palette, sideways = cut?.sideways ?: rememberScrollState())
    is MdRule -> Box(Modifier.fillMaxWidth().height(Fast.size.hairline).background(palette.rule))
    is MdImage -> ImagePlaceholder(block, palette)
  }
}

@Composable
private fun InlineText(inline: MdInline, palette: MdPalette, style: TextStyle, modifier: Modifier = Modifier) {
  if (inline.spans.isEmpty()) {
    BasicText(inline.text, modifier, style = style, color = { palette.body })
    return
  }
  val opensFiles = LocalFileLinks.current != null
  val annotated = remember(inline, palette, opensFiles) { inline.toAnnotated(palette, opensFiles) }
  FileLinkText(annotated, style, { palette.body }, modifier)
}

@Composable
private fun Heading(block: MdHeading, palette: MdPalette) {
  val type = Fast.type
  val style = type.headings[(block.level - 1).coerceIn(0, type.headings.lastIndex)]
  if (block.text.spans.isEmpty()) {
    BasicText(block.text.text, style = style, color = { palette.strong })
    return
  }
  val opensFiles = LocalFileLinks.current != null
  val annotated = remember(block.text, palette, opensFiles) { block.text.toAnnotated(palette, opensFiles) }
  FileLinkText(annotated, style, { palette.strong })
}

private fun languageLabel(language: String?): String {
  val raw = language?.trim()
  if (raw.isNullOrEmpty()) return "Text"
  return when (raw.lowercase()) {
    "cpp", "c++" -> "C++"
    "cs", "csharp" -> "C#"
    "sql" -> "SQL"
    "js" -> "JavaScript"
    "ts" -> "TypeScript"
    "tsx" -> "TSX"
    "jsx" -> "JSX"
    "json" -> "JSON"
    "html" -> "HTML"
    "css" -> "CSS"
    "sh" -> "Shell"
    "bash" -> "Bash"
    "kt", "kotlin" -> "Kotlin"
    "yaml", "yml" -> "YAML"
    else -> raw.replaceFirstChar { it.uppercase() }
  }
}

fun highlighted(code: String, spans: List<CodeSpan>, syntax: SyntaxColors): AnnotatedString {
  if (spans.isEmpty()) return AnnotatedString(code)
  val builder = AnnotatedString.Builder(code)
  val len = code.length
  for (index in spans.indices) {
    val span = spans[index]
    val start = span.start.coerceIn(0, len)
    val end = span.end.coerceIn(start, len)
    builder.addStyle(syntax.span(span.token), start, end)
  }
  return builder.toAnnotatedString()
}

@Composable
@NonRestartableComposable
private fun CodeBlock(block: MdCode, palette: MdPalette, sideways: ScrollState) {
  val theme = Fast.theme
  Column(Modifier.fillMaxWidth()) {
    Box(Modifier.fillMaxWidth().background(palette.codeBg, theme.radius.codeShape)) {
      CodeText(block, palette, Modifier.padding(horizontal = 14.dp, vertical = 12.dp), sideways)
    }
    CodeHeader(block, palette)
  }
}

@Composable
@NonRestartableComposable
private fun CodeHeader(block: MdCode, palette: MdPalette) {
  Row(Modifier.fillMaxWidth().heightIn(min = Fast.size.codeHeaderHeight), verticalAlignment = Alignment.CenterVertically) {
    Txt(languageLabel(block.language), Fast.type.caption, palette.codeLabel, Modifier.weight(1f), maxLines = 1)
    CopyButton(block.code, "Copy code")
    TranscriptOverflow("Code actions", block.code, "code.txt")
  }
}

@Composable
internal fun TranscriptOverflow(label: String, text: String, filename: String) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var open by remember(text) { mutableStateOf(false) }
  Box {
    IconButton(Glyphs.Dots, label, { open = true }, tint = Fast.colors.iconMuted, iconSize = 20.dp)
    FastMenu(open, { open = false }) {
      FastMenuItem("Copy") { open = false; copyToClipboard(context, text) }
      FastMenuItem("Share") { open = false; scope.launch { shareText(context, text, filename) } }
    }
  }
}

@Composable
internal fun CopyButton(text: String, label: String, sensitive: Boolean = false) {
  val theme = Fast.theme
  val context = LocalContext.current
  var copies by remember(text) { mutableIntStateOf(0) }
  val latestCopy = copies
  val copied = latestCopy > 0
  if (copied) {
    LaunchedEffect(text, latestCopy) {
      delay(2_000)
      if (copies == latestCopy) copies = 0
    }
  }
  Pressable(
    onClick = {
      copyToClipboard(context, text, sensitive)
      copies++
    },
    modifier = Modifier.heightIn(min = theme.size.touch).widthIn(min = theme.size.touch).clip(theme.radius.fieldShape),
    label = if (copied) "Copied" else label,
  ) {
    if (copied) {
      Row(Modifier.padding(horizontal = theme.space.unit * 2), Arrangement.spacedBy(theme.space.unit), Alignment.CenterVertically) {
        Icon(Glyphs.Check, theme.colors.primaryText, theme.size.iconCode)
        Txt("Copied", theme.type.captionMedium, theme.colors.primaryText, maxLines = 1)
      }
    } else Icon(Glyphs.Copy, theme.colors.iconMuted, 20.dp)
  }
}

@Composable
private fun CodeText(block: MdCode, palette: MdPalette, codeModifier: Modifier, sideways: ScrollState) {
  val theme = Fast.theme
  val style = theme.type.code
  Box(Modifier.fillMaxWidth().horizontalScroll(sideways)) {
    if (block.highlights.isEmpty()) {
      BasicText(block.code, codeModifier, style = style, color = { palette.codeText }, softWrap = false)
    } else {
      val text = remember(block, theme.syntax) { highlighted(block.code, block.highlights, theme.syntax) }
      BasicText(text, codeModifier, style = style, color = { palette.codeText }, softWrap = false)
    }
  }
}

internal val LocalCodeTextMeasurer = compositionLocalOf<TextMeasurer?> { null }

@Immutable
internal class ColumnWidths(val values: IntArray)

/** What the pieces of one code block or table share, so they line up and scroll sideways together. It outlives the parsed block and does not keep it. */
@Stable
class CutBlock {
  val sideways = ScrollState(0)

  /** The code's width in every piece of a finished block. It only grows: a narrower piece would pull the shared scroll back. */
  internal var codeWidth by mutableIntStateOf(0)
    private set

  internal var columnWidths = ColumnWidths(IntArray(0))
  internal var lastTableMeasureMs = 0L
  internal var lastTableRows = -1
  private var measured = WeakReference<MdBlock>(null)

  internal fun widen(width: Int) {
    codeWidth = width.coerceIn(codeWidth, WIDEST_MINIMUM)
  }

  internal fun measureOnce(whole: MdBlock, measure: () -> Unit) {
    if (measured.get() === whole) return
    measure()
    measured = WeakReference(whole)
  }
}

/** Compose refuses a larger minimum width. */
private const val WIDEST_MINIMUM = 262_142

private fun Modifier.sharesWidth(cut: CutBlock): Modifier =
  layout { measurable, constraints ->
    val code = measurable.measure(constraints.copy(minWidth = cut.codeWidth))
    cut.widen(code.width)
    layout(code.width, code.height) { code.place(0, 0) }
  }

/** One piece of a long reply. A code block's pieces read as one block whose header copies all of it. */
@Composable
@NonRestartableComposable
fun MarkdownPiece(
  block: MdBlock, palette: MdPalette, cut: CutBlock?, unfinishedLine: Boolean,
  piece: ReplyPiece? = null, part: MdBlock = block,
) {
  if (cut != null && piece?.kind == PieceKind.Code) CodePiece(block as MdCode, part as MdCode, piece, palette, cut)
  else if (cut != null && piece?.kind == PieceKind.Table) TablePiece(block as MdTable, part as MdTable, piece, palette, cut, unfinishedLine)
  else MarkdownBlock(part, palette, cut, unfinishedLine)
}

@Composable
private fun CodePiece(whole: MdCode, part: MdCode, piece: ReplyPiece, palette: MdPalette, cut: CutBlock) {
  val theme = Fast.theme
  val measurer = LocalCodeTextMeasurer.current ?: rememberTextMeasurer(cacheSize = 0)
  val density = LocalDensity.current
  val pad = 14.dp
  cut.measureOnce(whole) {
    val longest = whole.code.lineSequence().maxBy { line -> line.sumOf { if (it < FIRST_WIDE) 1 else 2 } }.take(ReplyPieces.CODE_CHARS)
    cut.widen(measurer.measure(longest, theme.type.code, softWrap = false, maxLines = 1).size.width + with(density) { pad.roundToPx() } * 2)
  }
  val shape = theme.radius.codeShape
  val above = if (piece.part == 0) 0.dp else theme.radius.code
  val below = if (piece.ends) 0.dp else theme.radius.code
  Column(
    Modifier
      .fillMaxWidth()
      .cutAway(above, below)
      .background(palette.codeBg, shape)
      .padding(top = above, bottom = below)
  ) {
    CodeText(
      part,
      palette,
      Modifier.sharesWidth(cut).padding(start = pad, end = pad, top = if (piece.part == 0) 12.dp else 0.dp, bottom = if (piece.ends) 12.dp else 0.dp),
      cut.sideways,
    )
    if (piece.hidden > 0) {
      Txt("${"%,d".format(piece.hidden)} more characters on this line. Copy has them all.", theme.type.label, palette.codeLabel, Modifier.padding(start = pad, end = pad, bottom = pad))
    }
  }
  if (piece.ends) CodeHeader(whole, palette)
}

/** Where characters as wide as two begin. */
private const val FIRST_WIDE = '\u1100'

/** Leaves out [above] and [below] of a frame drawn around this, where the pieces next to it go on. */
private fun Modifier.cutAway(above: Dp, below: Dp): Modifier =
  if (above == 0.dp && below == 0.dp) this
  else
    clipToBounds().layout { measurable, constraints ->
      val frame = measurable.measure(constraints)
      layout(frame.width, (frame.height - above.roundToPx() - below.roundToPx()).coerceAtLeast(0)) { frame.place(0, -above.roundToPx()) }
    }

@Composable
@NonRestartableComposable
private fun MdListView(block: MdList, palette: MdPalette, unfinishedLine: Boolean) {
  val type = Fast.type
  val space = Fast.space
  Column(verticalArrangement = Arrangement.spacedBy(space.unit)) {
    block.items.forEachIndexed { index, item ->
      Row {
        val marker =
          when {
            item.checked == true -> "☑"
            item.checked == false -> "☐"
            block.ordered -> "${block.start + index}."
            else -> "•"
          }
        Txt(
          marker,
          type.body,
          if (item.checked == true) palette.link else palette.body,
          Modifier.widthIn(min = if (type.body == type.assistant) 20.dp else Fast.size.listMarkerMinWidth).padding(end = space.listMarkerGap),
          maxLines = 1,
        )
        MarkdownBlocks(item.blocks, palette, Modifier.weight(1f), unfinishedLine && index == block.items.lastIndex)
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun Quote(block: MdQuote, palette: MdPalette, unfinishedLine: Boolean) {
  val barWidth = Fast.size.quoteBar
  MarkdownBlocks(
    block.blocks,
    palette,
    Modifier
      .drawBehind { drawRect(palette.quoteBar, Offset.Zero, Size(barWidth.toPx(), size.height)) }
      .padding(start = barWidth + Fast.space.quoteGap),
    unfinishedLine,
  )
}

@Composable
@NonRestartableComposable
private fun TablePiece(whole: MdTable, part: MdTable, piece: ReplyPiece, palette: MdPalette, cut: CutBlock, unfinishedLine: Boolean) {
  val theme = Fast.theme
  val type = theme.type
  val density = LocalDensity.current
  val fonts = LocalFontFamilyResolver.current
  val direction = LocalLayoutDirection.current
  val nowMs = if (unfinishedLine) SystemClock.uptimeMillis() else 0L
  val skipStreamingMeasure = unfinishedLine &&
    cut.columnWidths.values.size == whole.columns &&
    whole.rows.size == cut.lastTableRows &&
    nowMs - cut.lastTableMeasureMs < TABLE_STREAM_DEBOUNCE_MS
  if (!skipStreamingMeasure) {
    cut.measureOnce(whole) {
      val resolvedHeader = resolveDefaults(type.footnoteBold, direction)
      val resolvedBody = resolveDefaults(type.footnote, direction)
      val cellPad = with(density) { theme.space.tableCellPadH.roundToPx() } * 2
      fun widthOf(cell: MdInline, cellPalette: MdPalette, resolved: TextStyle) =
        ceil(MultiParagraphIntrinsics(cell.toAnnotated(cellPalette), resolved, emptyList(), density, fonts).maxIntrinsicWidth).toInt()
      cut.columnWidths = ColumnWidths(
        IntArray(whole.columns) { column ->
          val named = whole.header.getOrNull(column)?.let { widthOf(it, palette.tableHeader, resolvedHeader) } ?: 0
          val longest = whole.rows.mapNotNull { it.getOrNull(column) }.sortedByDescending { it.text.length }.take(CELLS_MEASURED)
          maxOf(named, longest.maxOfOrNull { widthOf(it, palette, resolvedBody) } ?: 0) + cellPad
        }
      )
      cut.lastTableRows = whole.rows.size
      if (unfinishedLine) cut.lastTableMeasureMs = nowMs
    }
  }
  Table(part.completedRows(unfinishedLine && piece.ends), palette, piece, cut.columnWidths, cut.sideways)
}

private const val TABLE_STREAM_DEBOUNCE_MS = 250L

/** Measuring this many of a column's longest cells finds its exact width in any table of up to so many rows. */
private const val CELLS_MEASURED = 32

@Composable
private fun MdTable.completedRows(unfinishedLine: Boolean): MdTable {
  if (!unfinishedLine || rows.isEmpty()) return this
  val complete = rows.subList(0, rows.lastIndex)
  return remember(header, complete) { copy(rows = complete) }
}

@Composable
private fun Table(block: MdTable, palette: MdPalette, piece: ReplyPiece? = null, fixed: ColumnWidths? = null, sideways: ScrollState = rememberScrollState()) {
  val theme = Fast.theme
  val type = theme.type
  val shape = theme.radius.codeShape
  val headerStyle = type.footnoteBold
  val header = piece == null || piece.part == 0
  val above = if (header) 0.dp else theme.radius.code
  val below = if (piece == null || piece.ends) 0.dp else theme.radius.code
  val fixedWidths = fixed?.values
  val columns = fixedWidths?.size ?: block.columns
  if (columns == 0) return
  val cellPadH = theme.space.tableCellPadH
  val cellPadV = theme.space.tableCellPadV
  val maxCell = theme.size.tableCellMaxWidth
  val headerHeight = remember { IntArray(1) }
  Box(Modifier.fillMaxWidth().horizontalScroll(sideways)) {
    Layout(
      modifier =
        Modifier
          .cutAway(above, below)
          .clip(shape)
          .drawBehind { if (header) drawRect(palette.codeBg, Offset.Zero, Size(size.width, headerHeight[0].toFloat())) }
          .border(theme.size.hairline, palette.codeHeaderRule, shape)
          .padding(top = above, bottom = below),
      content = {
        if (header) {
          for (c in 0 until columns) {
            val cell = block.header.getOrNull(c)
            Box(Modifier.padding(horizontal = cellPadH, vertical = cellPadV)) {
              if (cell != null) InlineText(cell, palette.tableHeader, headerStyle)
            }
          }
        }
        for (row in block.rows) {
          for (c in 0 until columns) {
            val cell = row.getOrNull(c)
            Box(Modifier.padding(horizontal = cellPadH, vertical = cellPadV)) {
              if (cell != null) InlineText(cell, palette, type.footnote)
            }
          }
        }
      },
    ) { measurables, _ ->
      val cellConstraints = Constraints(maxWidth = maxCell.roundToPx())
      val placeables = measurables.mapIndexed { i, cell -> cell.measure(if (fixedWidths == null) cellConstraints else Constraints(maxWidth = minOf(fixedWidths[i % columns], cellConstraints.maxWidth))) }
      val rowCount = placeables.size / columns
      val widths = IntArray(columns) { if (fixedWidths == null) 0 else minOf(fixedWidths[it], cellConstraints.maxWidth) }
      val heights = IntArray(rowCount)
      placeables.forEachIndexed { i, p ->
        val r = i / columns
        val c = i % columns
        if (p.width > widths[c]) widths[c] = p.width
        if (p.height > heights[r]) heights[r] = p.height
      }
      headerHeight[0] = heights.firstOrNull() ?: 0
      val totalW = widths.sum()
      val totalH = heights.sum()
      layout(totalW, totalH) {
        var y = 0
        for (r in 0 until rowCount) {
          var x = 0
          for (c in 0 until columns) {
            placeables[r * columns + c].place(x, y)
            x += widths[c]
          }
          y += heights[r]
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun ImagePlaceholder(block: MdImage, palette: MdPalette) {
  val type = Fast.type
  Txt(
    if (block.alt.isBlank()) block.url else "${block.alt} (${block.url})",
    type.label,
    palette.link,
    Modifier.background(palette.codeBg, Fast.radius.smallShape).padding(Fast.space.codePad),
  )
}
