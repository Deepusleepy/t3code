package dev.deepu.fast.app.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.*

private val singleRow = RoundedCornerShape(18.dp)
private val firstRow = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
private val lastRow = RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp)
private val middleRow = RoundedCornerShape(0.dp)
private val projectShape = RoundedCornerShape(5.dp)

internal class ChatStyles(type: FastType) {
  val section = type.labelMedium.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
  val title = type.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp)
  val meta = type.label.copy(fontSize = 13.5.sp, lineHeight = 20.sp)
  val time = type.labelTnum.copy(fontSize = 13.5.sp)
}

internal val LocalChatStyles = staticCompositionLocalOf<ChatStyles> { error("Missing chat styles") }

@Composable
internal fun SectionHeading(title: String, count: Int, action: @Composable () -> Unit = {}) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(min = 38.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
    Txt(title, LocalChatStyles.current.section, Fast.colors.foregroundMuted)
    Txt(count.toString(), Fast.type.labelMediumTnum, Fast.colors.foregroundTertiary)
    Spacer(Modifier.weight(1f))
    action()
  }
}

@Composable
internal fun Modifier.groupRow(first: Boolean, last: Boolean): Modifier {
  val shape = when {
    first && last -> singleRow
    first -> firstRow
    last -> lastRow
    else -> middleRow
  }
  val line = Fast.colors.border
  return padding(horizontal = 16.dp).clip(shape)
    .background(Fast.colors.groupedCard).then(if (first) Modifier else Modifier.drawBehind {
      drawLine(line, Offset(44.dp.toPx(), 0f), Offset(size.width, 0f), 1f)
    })
}

@Composable
internal fun ChatRow(
  row: ThreadListRow,
  warm: WarmHandles,
  open: (ThreadRef) -> Unit,
  menu: ((ThreadRef) -> Unit)?,
  modifier: Modifier,
  first: Boolean,
  last: Boolean,
  artwork: (@Composable (ThreadListRow) -> Unit)?,
) {
  countComposition("ThreadRow")
  val colors = Fast.colors
  val styles = LocalChatStyles.current
  val computer = LocalHostLabels.current[row.ref.environmentId] ?: row.environmentLabel
  val subtitle = remember(row.projectTitle, computer) {
    listOfNotNull(row.projectTitle, computer).filter(String::isNotBlank).joinToString(" · ")
  }
  val status = row.status.look(colors)
  Row(
    modifier.groupRow(first, last).fillMaxWidth().openGesture(row.ref, warm, open, menu)
      .then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .heightIn(min = 66.dp).padding(horizontal = 14.dp, vertical = 11.dp),
    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(20.dp).clip(projectShape)) {
      if (artwork == null) ProjectChip(row.projectTitle, size = 20.dp) else artwork(row)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Txt(row.displayTitle(), styles.title, colors.foreground, Modifier.weight(1f), maxLines = 1)
        if (row.unread) Dot(colors.primaryText, 6.dp)
        RowTime(row)
      }
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        row.providerInstanceId?.let { ProviderMark(LocalDrivers.current[row.ref.environmentId]?.get(it) ?: it.substringBefore(':'), size = 14.dp) }
        Txt(subtitle, styles.meta, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
        if (row.pinned) Icon(Glyphs.Pin, colors.iconMuted, 14.dp)
        if (status != null) {
          Icon(status.glyph, status.color, 14.dp)
          Txt(status.label, styles.meta, status.color, maxLines = 1)
        }
      }
    }
  }
}

@Composable
private fun RowTime(row: ThreadListRow) {
  val now = LocalTicker.current.coarse.value
  val until = row.snoozedUntilEpochMs
  val since = row.statusSinceEpochMs
  val time = when {
    row.snoozedIndefinitely -> "∞"
    until != null -> Format.relative(now, until)
    since != null && row.status.look(Fast.colors)?.timed == true -> Format.elapsed(since, LocalTicker.current.now.value)
    else -> Format.relative(row.settledAtEpochMs ?: row.updatedAtEpochMs, now)
  }
  Txt(time, LocalChatStyles.current.time, Fast.colors.foregroundMuted, maxLines = 1)
}
