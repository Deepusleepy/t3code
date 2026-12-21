package dev.deepu.fast.app.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.MdPalette
import dev.deepu.fast.app.theme.SyntaxColors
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

fun MdInline.toAnnotated(palette: MdPalette): AnnotatedString {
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
      InlineStyle.Code -> builder.addStyle(palette.codeSpan, start, end)
      InlineStyle.Link -> {
        val url = span.url
        if (url != null) {
          builder.addLink(LinkAnnotation.Url(url, palette.linkStyles), start, end)
        } else {
          builder.addStyle(palette.linkSpan, start, end)
        }
      }
    }
  }
  return builder.toAnnotatedString()
}

@Composable
fun MarkdownBlocks(blocks: List<MdBlock>, palette: MdPalette, modifier: Modifier = Modifier) {
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Fast.space.blockGap)) {
    for (block in blocks) MarkdownBlock(block, palette)
  }
}

@Composable
fun MarkdownBlock(block: MdBlock, palette: MdPalette) {
  when (block) {
    is MdParagraph -> InlineText(block.text, palette, Fast.type.body)
    is MdHeading -> Heading(block, palette)
    is MdCode -> CodeBlock(block, palette)
    is MdList -> MdListView(block, palette)
    is MdQuote -> Quote(block, palette)
    is MdTable -> Table(block, palette)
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
  val annotated = remember(inline, palette) { inline.toAnnotated(palette) }
  BasicText(annotated, modifier, style = style, color = { palette.body })
}

@Composable
private fun Heading(block: MdHeading, palette: MdPalette) {
  val type = Fast.type
  val style = type.headings[(block.level - 1).coerceIn(0, type.headings.lastIndex)]
  if (block.text.spans.isEmpty()) {
    BasicText(block.text.text, style = style, color = { palette.strong })
    return
  }
  val annotated = remember(block.text, palette) { block.text.toAnnotated(palette) }
  BasicText(annotated, style = style, color = { palette.strong })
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
fun CodeBlock(block: MdCode, palette: MdPalette, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val shape = theme.radius.codeShape
  Column(
    modifier
      .fillMaxWidth()
      .background(palette.codeBg, shape)
      .border(theme.size.hairline, palette.rule, shape)
  ) {
    CodeHeader(block, palette)
    CodeText(block, palette, Modifier.padding(theme.space.codePad))
  }
}

@Composable
private fun CodeHeader(block: MdCode, palette: MdPalette) {
  val theme = Fast.theme
  val type = theme.type
  val context = LocalContext.current
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = theme.size.codeHeaderHeight)
      .drawBehind {
        drawRect(palette.codeHeaderRule, Offset(0f, size.height - 1f), Size(size.width, 1f))
      }
      .padding(start = theme.space.codePad),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(
      languageLabel(block.language),
      type.captionMedium,
      palette.codeLabel,
      Modifier.weight(1f),
      maxLines = 1,
    )
    IconButton(
      Glyphs.Copy,
      "Copy code",
      onClick = { copyToClipboard(context, block.code) },
      tint = palette.codeLabel,
      iconSize = theme.size.iconCode,
      modifier = Modifier.height(theme.size.codeHeaderHeight),
    )
  }
}

@Composable
private fun CodeText(block: MdCode, palette: MdPalette, codeModifier: Modifier) {
  val theme = Fast.theme
  val type = theme.type
  Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
    if (block.highlights.isEmpty()) {
      BasicText(block.code, codeModifier, style = type.code, color = { palette.codeText }, softWrap = false)
    } else {
      val text = remember(block, theme.syntax) { highlighted(block.code, block.highlights, theme.syntax) }
      BasicText(text, codeModifier, style = type.code, color = { palette.codeText }, softWrap = false)
    }
  }
}

/** One piece of a long reply. A code block's pieces read as one block whose header copies all of it. */
@Composable
fun MarkdownPiece(blocks: List<MdBlock>, piece: ReplyPiece, palette: MdPalette) {
  val part = remember(blocks, piece) { piece.slice(blocks) }
  when (part) {
    is MdCode -> if (piece.kind == PieceKind.Code) CodePiece(blocks[piece.block] as MdCode, part, piece, palette) else CodeBlock(part, palette)
    is MdTable -> Table(part, palette, header = piece.part == 0)
    else -> MarkdownBlock(part, palette)
  }
}

@Composable
private fun CodePiece(whole: MdCode, part: MdCode, piece: ReplyPiece, palette: MdPalette) {
  val theme = Fast.theme
  val pad = theme.space.codePad
  val top = if (piece.part == 0) theme.radius.code else 0.dp
  val bottom = if (piece.ends) theme.radius.code else 0.dp
  Column(Modifier.fillMaxWidth().background(palette.codeBg, RoundedCornerShape(top, top, bottom, bottom))) {
    if (piece.part == 0) CodeHeader(whole, palette)
    CodeText(part, palette, Modifier.padding(start = pad, end = pad, top = if (piece.part == 0) pad else 0.dp, bottom = if (piece.ends) pad else 0.dp))
  }
}

@Composable
private fun MdListView(block: MdList, palette: MdPalette) {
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
          Modifier.widthIn(min = Fast.size.listMarkerMinWidth).padding(end = space.listMarkerGap),
          maxLines = 1,
        )
        MarkdownBlocks(item.blocks, palette, Modifier.weight(1f))
      }
    }
  }
}

@Composable
private fun Quote(block: MdQuote, palette: MdPalette) {
  val barWidth = Fast.size.quoteBar
  MarkdownBlocks(
    block.blocks,
    palette,
    Modifier
      .drawBehind { drawRect(palette.quoteBar, Offset.Zero, Size(barWidth.toPx(), size.height)) }
      .padding(start = barWidth + Fast.space.quoteGap),
  )
}

@Composable
private fun Table(block: MdTable, palette: MdPalette, header: Boolean = true) {
  val theme = Fast.theme
  val type = theme.type
  val shape = theme.radius.codeShape
  val headerStyle = type.footnoteBold
  val columns = maxOf(block.header.size, block.rows.maxOfOrNull { it.size } ?: 0)
  if (columns == 0) return
  val cellPadH = theme.space.tableCellPadH
  val cellPadV = theme.space.tableCellPadV
  val maxCell = theme.size.tableCellMaxWidth
  val headerHeight = remember { IntArray(1) }
  Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
    Layout(
      modifier =
        Modifier
          .clip(shape)
          .drawBehind { if (header) drawRect(palette.codeBg, Offset.Zero, Size(size.width, headerHeight[0].toFloat())) }
          .border(theme.size.hairline, palette.rule, shape),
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
      val placeables = measurables.map { it.measure(cellConstraints) }
      val rowCount = placeables.size / columns
      val widths = IntArray(columns)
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
private fun ImagePlaceholder(block: MdImage, palette: MdPalette) {
  val type = Fast.type
  Txt(
    if (block.alt.isBlank()) block.url else "${block.alt} (${block.url})",
    type.label,
    palette.link,
    Modifier.background(palette.codeBg, Fast.radius.smallShape).padding(Fast.space.codePad),
  )
}
