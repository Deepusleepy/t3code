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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.FastTheme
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
data class MdPalette(
  val body: Color,
  val strong: Color,
  val link: Color,
  val inlineCode: Color,
  val codeBg: Color,
  val codeText: Color,
  val rule: Color,
  val quoteBar: Color,
)

fun FastColors.assistantMarkdown() =
  MdPalette(mdBody, mdStrong, mdLink, foregroundMuted, mdCodeBg, mdCodeText, mdRule, mdRule)

fun FastColors.userMarkdown() =
  MdPalette(
    userBubbleForeground,
    userBubbleForeground,
    mdLink,
    userBubbleForegroundMuted,
    mdUserFenceBg,
    userBubbleForeground,
    userBubbleForeground,
    userBubbleForeground,
  )

fun MdInline.toAnnotated(palette: MdPalette, theme: FastTheme): AnnotatedString {
  if (spans.isEmpty()) return AnnotatedString(text)
  val type = theme.type
  return buildAnnotatedString {
    append(text)
    for (span in spans) {
      val start = span.start.coerceIn(0, text.length)
      val end = span.end.coerceIn(start, text.length)
      when (span.style) {
        InlineStyle.Bold -> addStyle(SpanStyle(fontWeight = type.bold, color = palette.strong), start, end)
        InlineStyle.Italic -> addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, end)
        InlineStyle.Strike -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, end)
        InlineStyle.Code ->
          addStyle(
            SpanStyle(fontFamily = type.mono, fontSize = type.codeScale.em, color = palette.inlineCode),
            start,
            end,
          )
        InlineStyle.Link -> {
          val url = span.url
          if (url != null) {
            addLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = palette.link))), start, end)
          } else {
            addStyle(SpanStyle(color = palette.link), start, end)
          }
        }
      }
    }
  }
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
    MdRule ->
      Box(Modifier.fillMaxWidth().height(Fast.size.hairline).background(palette.rule))
    is MdImage -> ImagePlaceholder(block, palette)
  }
}

@Composable
private fun InlineText(inline: MdInline, palette: MdPalette, style: TextStyle, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val annotated = remember(inline, palette, theme) { inline.toAnnotated(palette, theme) }
  BasicText(annotated, modifier, style = style, color = { palette.body })
}

@Composable
private fun Heading(block: MdHeading, palette: MdPalette) {
  val type = Fast.type
  val size = type.headingSizes[(block.level - 1).coerceIn(0, type.headingSizes.lastIndex)]
  val style =
    remember(size, type) {
      type.body.copy(fontSize = size, lineHeight = (size.value * type.headingLineHeightScale).sp, fontWeight = type.bold)
    }
  val theme = Fast.theme
  val annotated = remember(block.text, palette, theme) { block.text.toAnnotated(palette, theme) }
  BasicText(annotated, style = style, color = { palette.strong })
}

private val languageLabels =
  mapOf(
    "cpp" to "C++",
    "c++" to "C++",
    "cs" to "C#",
    "csharp" to "C#",
    "sql" to "SQL",
    "js" to "JavaScript",
    "ts" to "TypeScript",
    "tsx" to "TSX",
    "jsx" to "JSX",
    "json" to "JSON",
    "html" to "HTML",
    "css" to "CSS",
    "sh" to "Shell",
    "bash" to "Bash",
    "kt" to "Kotlin",
    "yaml" to "YAML",
    "yml" to "YAML",
  )

private fun languageLabel(language: String?): String {
  val raw = language?.trim().orEmpty()
  if (raw.isEmpty()) return "Text"
  return languageLabels[raw.lowercase()] ?: raw.replaceFirstChar { it.uppercase() }
}

fun highlighted(code: String, spans: List<CodeSpan>, syntax: SyntaxColors): AnnotatedString {
  if (spans.isEmpty()) return AnnotatedString(code)
  val builder = AnnotatedString.Builder(code)
  for (span in spans) {
    val start = span.start.coerceIn(0, code.length)
    val end = span.end.coerceIn(start, code.length)
    builder.addStyle(SpanStyle(color = syntax.of(span.token)), start, end)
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
  val shape = RoundedCornerShape(theme.radius.code)
  val codeStyle = remember(type) { type.body.copy(fontFamily = type.mono, fontSize = type.body.fontSize * type.codeScale, lineHeight = type.body.lineHeight * type.codeScale) }
  val text = remember(block, theme.syntax) { highlighted(block.code, block.highlights, theme.syntax) }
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
          drawRect(palette.codeText.copy(alpha = 0.2f), Offset(0f, size.height - 1f), Size(size.width, 1f))
        }
        .padding(start = theme.space.codePad),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Txt(
        languageLabel(block.language),
        type.caption.copy(fontWeight = type.medium),
        palette.codeText.copy(alpha = 0.6f),
        Modifier.weight(1f),
        maxLines = 1,
      )
      IconButton(
        Glyphs.Copy,
        onClick = { copyToClipboard(context, block.code) },
        tint = palette.codeText.copy(alpha = 0.6f),
        iconSize = theme.size.iconCode,
        modifier = Modifier.height(theme.size.codeHeaderHeight),
      )
    }
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
      BasicText(
        text,
        Modifier.padding(theme.space.codePad),
        style = codeStyle,
        color = { palette.codeText },
        softWrap = false,
      )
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
  val shape = RoundedCornerShape(theme.radius.code)
  val headerStyle = remember(type) { type.footnote.copy(fontWeight = type.bold) }
  val columns = maxOf(block.header.size, block.rows.maxOfOrNull { it.size } ?: 0)
  if (columns == 0) return
  val cellPadH = theme.space.tableCellPadH
  val cellPadV = theme.space.tableCellPadV
  val maxCell = theme.size.tableCellMaxWidth
  val headerHeight = remember { IntArray(1) }
  Box(
    Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
  ) {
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
            if (cell != null) InlineText(cell, palette.copy(body = palette.strong), headerStyle)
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
    Modifier
      .background(palette.codeBg, RoundedCornerShape(Fast.radius.small))
      .padding(Fast.space.codePad),
  )
}
