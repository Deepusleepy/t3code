package dev.deepu.fast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.em
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.FastType
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.SyntaxColors
import dev.deepu.fast.core.model.CodeSpan
import dev.deepu.fast.core.model.InlineStyle
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdInline
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable

@Immutable
class MdPalette(
  val body: Color,
  val strong: Color,
  val link: Color,
  val inlineCode: Color,
  val codeBg: Color,
  val codeText: Color,
  val rule: Color,
  val quoteBar: Color,
  val boldSpan: SpanStyle,
  val italicSpan: SpanStyle,
  val strikeSpan: SpanStyle,
  val codeSpan: SpanStyle,
  val linkSpan: SpanStyle,
  val linkStyles: TextLinkStyles,
) {
  val codeHeaderRule = codeText.copy(alpha = 0.2f)
  val codeLabel = codeText.copy(alpha = 0.6f)
  val tableHeader: MdPalette by lazy(LazyThreadSafetyMode.NONE) {
    MdPalette(strong, strong, link, inlineCode, codeBg, codeText, rule, quoteBar, boldSpan, italicSpan, strikeSpan, codeSpan, linkSpan, linkStyles)
  }
}

private val sharedItalicSpan = SpanStyle(fontStyle = FontStyle.Italic)
private val sharedStrikeSpan = SpanStyle(textDecoration = TextDecoration.LineThrough)

fun FastColors.assistantMarkdown(type: FastType): MdPalette {
  val linkSpan = SpanStyle(color = mdLink)
  return MdPalette(
    body = mdBody,
    strong = mdStrong,
    link = mdLink,
    inlineCode = foregroundMuted,
    codeBg = mdCodeBg,
    codeText = mdCodeText,
    rule = mdRule,
    quoteBar = mdRule,
    boldSpan = SpanStyle(fontWeight = type.bold, color = mdStrong),
    italicSpan = sharedItalicSpan,
    strikeSpan = sharedStrikeSpan,
    codeSpan = SpanStyle(fontFamily = type.mono, fontSize = type.codeScale.em, color = foregroundMuted),
    linkSpan = linkSpan,
    linkStyles = TextLinkStyles(linkSpan),
  )
}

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
    MdRule -> Box(Modifier.fillMaxWidth().height(Fast.size.hairline).background(palette.rule))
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

fun copyToClipboard(context: Context, text: String) {
  val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
  clipboard.setPrimaryClip(ClipData.newPlainText("text", text))
}

@Composable
fun CodeBlock(block: MdCode, palette: MdPalette, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val type = theme.type
  val shape = theme.radius.codeShape
  val context = LocalContext.current
  Column(
    modifier
      .fillMaxWidth()
      .background(palette.codeBg, shape)
      .border(theme.size.hairline, palette.rule, shape)
  ) {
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
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
      if (block.highlights.isEmpty()) {
        BasicText(
          block.code,
          Modifier.padding(theme.space.codePad),
          style = type.code,
          color = { palette.codeText },
          softWrap = false,
        )
      } else {
        val text = remember(block, theme.syntax) { highlighted(block.code, block.highlights, theme.syntax) }
        BasicText(
          text,
          Modifier.padding(theme.space.codePad),
          style = type.code,
          color = { palette.codeText },
          softWrap = false,
        )
      }
    }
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
private fun Table(block: MdTable, palette: MdPalette) {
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
          .drawBehind { drawRect(palette.codeBg, Offset.Zero, Size(size.width, headerHeight[0].toFloat())) }
          .border(theme.size.hairline, palette.rule, shape),
      content = {
        for (c in 0 until columns) {
          val cell = block.header.getOrNull(c)
          Box(Modifier.padding(horizontal = cellPadH, vertical = cellPadV)) {
            if (cell != null) InlineText(cell, palette.tableHeader, headerStyle)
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
