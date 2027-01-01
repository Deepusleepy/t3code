package dev.deepu.fast.app.debug

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.Txt

private val titles = listOf(
  "Refine the gradient editor", "Add export presets", "Fix clipped labels on mobile",
  "Update preview thumbnails", "Match the evening palette", "Review contrast and spacing",
  "Connect the color sampler", "Keep layers in sync", "Simplify the canvas controls",
)

@Composable
internal fun PreviewFeed(chats: Boolean, scroll: LazyListState, top: Dp, bottom: Dp, modifier: Modifier, stress: Boolean) {
  LazyColumn(
    modifier, scroll, contentPadding = PaddingValues(top = top, bottom = bottom),
    verticalArrangement = Arrangement.spacedBy(if (chats || stress) 8.dp else 16.dp),
  ) {
    if (stress) {
      items(60) { index ->
        val palette = when (index % 3) {
          0 -> listOf(Color(0xFF182151), Color(0xFF683BB4))
          1 -> listOf(Color(0xFF086167), Color(0xFF143977))
          else -> listOf(Color(0xFF9D2C54), Color(0xFF4A227C))
        }
        Column(
          Modifier.padding(horizontal = 10.dp).fillMaxWidth()
            .background(Brush.horizontalGradient(palette), RoundedCornerShape(16.dp)).padding(12.dp),
        ) {
          Txt(titles[index % titles.size], Fast.type.chatRow, Color.White, maxLines = 1)
          Txt("Sky · Violet 64%   Ridge · Indigo 82%   Glow · Coral 48%", Fast.type.meta, Color.White, maxLines = 1)
          Txt("Layer ${index + 1}   #7762F4   #FF879E   #FFCF77   100%", Fast.type.code, Color.White, maxLines = 1)
        }
      }
    } else if (chats) {
      items(12) { group ->
        Column(Modifier.padding(horizontal = G.rootInset)) {
          val name = listOf("Pinned", "Needs you", "Working", "Recent", "Yesterday").getOrElse(group) { "December ${31 - group}" }
          Txt("$name   4", Fast.type.section, Fast.colors.foregroundMuted, Modifier.padding(10.dp))
          Column(Modifier.background(Fast.colors.card, RoundedCornerShape(G.groupRadius))) {
            repeat(4) { row -> ChatRow(4 * group + row, row != 3) }
          }
        }
      }
    } else {
      items(36) { index ->
        Column(Modifier.fillMaxWidth().padding(horizontal = G.threadFeedInset), verticalArrangement = Arrangement.spacedBy(9.dp)) {
          when (index % 4) {
            0 -> Txt(
              "Can you bring out the warm light in the sky and keep the hills cool?",
              Fast.type.assistant, Fast.colors.foreground,
              Modifier.align(Alignment.End).fillMaxWidth(0.85f).background(Fast.colors.userBubble, RoundedCornerShape(G.groupRadius)).padding(14.dp),
            )
            1 -> {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ProviderMark(models[index % models.size].first, size = 20.dp)
                Txt("Updated 3 layers", Fast.type.section, Fast.colors.foregroundMuted)
              }
              Txt("The sky now fades from violet to apricot. I kept the foreground in deep blue so the ridge stays distinct.", Fast.type.assistant, Fast.colors.foreground)
            }
            2 -> {
              Txt(if (index % 8 == 2) "Golden hour" else "After sunset", FastDesign.rootTitle, Fast.colors.foreground)
              Landscape(index % 8 != 2)
            }
            else -> {
              Txt("Palette.kt", Fast.type.section, Fast.colors.foregroundMuted)
              Code()
              Txt("The preview uses the same color stops as the exported image.", Fast.type.assistant, Fast.colors.foreground)
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ChatRow(index: Int, divider: Boolean) {
  val colors = Fast.colors
  Row(
    Modifier.fillMaxWidth().heightIn(min = G.rowHeight).padding(horizontal = G.rowPaddingHorizontal),
    Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
  ) {
    ProviderMark(models[index % models.size].first, size = G.projectIcon)
    Column(Modifier.weight(1f)) {
      Txt(titles[index % titles.size], Fast.type.chatRow, colors.foreground, maxLines = 1)
      Txt(listOf("Studio", "Canvas", "Website")[index % 3] + "  ·  Laptop", Fast.type.meta, colors.foregroundMuted, maxLines = 1)
    }
    Txt("${index + 1}m", Fast.type.meta, colors.foregroundMuted)
  }
  if (divider) Spacer(Modifier.fillMaxWidth().padding(start = 44.dp).height(0.6.dp).background(colors.separator))
}

@Composable
private fun Code() {
  val dark = Fast.colors.isDark
  val keyword = if (dark) Color(0xFFFF87DE) else Color(0xFF9A2169)
  val function = if (dark) Color(0xFF7DD9FF) else Color(0xFF0064A4)
  val value = if (dark) Color(0xFFFFBF70) else Color(0xFFAC4400)
  val code = buildAnnotatedString {
    withStyle(SpanStyle(keyword)) { append("val ") }
    append("sky = ")
    withStyle(SpanStyle(function)) { append("verticalGradient") }
    append("(\n")
    listOf("7762F4", "FF879E", "FFCF77").forEach {
      withStyle(SpanStyle(function)) { append("    Color") }
      append("(")
      withStyle(SpanStyle(value)) { append("0xFF$it") }
      append("),\n")
    }
    append(")")
  }
  BasicText(
    code, Modifier.fillMaxWidth().background(Fast.colors.userBubble, RoundedCornerShape(16.dp)).padding(14.dp),
    style = Fast.type.code.copy(fontSize = 13.sp, color = Fast.colors.foreground),
  )
}

@Composable
private fun Landscape(night: Boolean) {
  val sky = if (night) listOf(Color(0xFF112461), Color(0xFF8E66FF), Color(0xFFFF78AB))
    else listOf(Color(0xFF7762F4), Color(0xFFFF879E), Color(0xFFFFCF77))
  Canvas(Modifier.fillMaxWidth().aspectRatio(1.72f).semantics { contentDescription = "Mountain ridges at sunset" }) {
    val bounds = Path().apply {
      addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, androidx.compose.ui.geometry.CornerRadius(16.dp.toPx())))
    }
    clipPath(bounds) {
      drawRect(Brush.verticalGradient(sky, endY = size.height * 0.72f))
      withTransform({ scale(size.width / 360f, size.height / 210f, Offset.Zero) }) {
        drawCircle(Color(0xFFFFF1BC), 31f, Offset(248f, 88f))
        fun ridge(color: Long, vararg points: Int) {
          val path = Path().apply {
            moveTo(0f, 210f)
            for (i in points.indices step 2) lineTo(points[i].toFloat(), points[i + 1].toFloat())
            lineTo(360f, 210f)
            close()
          }
          drawPath(path, Color(color))
        }
        ridge(0xFFA268AD, 0, 94, 64, 76, 112, 101, 167, 88, 241, 125, 360, 58)
        ridge(0xFF6749AD, 0, 65, 53, 95, 71, 92, 181, 143, 261, 122, 303, 91, 360, 109)
        ridge(0xFF383079, 0, 118, 84, 136, 140, 129, 233, 162, 318, 103, 360, 87)
        ridge(0xFF141F4B, 0, 124, 127, 165, 157, 161, 206, 180, 310, 146, 360, 129)
      }
    }
  }
}
