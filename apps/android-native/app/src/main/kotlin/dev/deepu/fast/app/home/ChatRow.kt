package dev.deepu.fast.app.home

import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.*

private val singleRow = RoundedCornerShape(G.groupRadius)
private val firstRow = RoundedCornerShape(topStart = G.groupRadius, topEnd = G.groupRadius)
private val lastRow = RoundedCornerShape(bottomStart = G.groupRadius, bottomEnd = G.groupRadius)
private val middleRow = RoundedCornerShape(0.dp)
private val projectShape = RoundedCornerShape(G.projectIconRadius)

internal class ChatStyles(type: FastType) {
  val section = type.section
  val title = type.chatRow
  val meta = type.meta
  val time = type.meta.copy(fontFeatureSettings = "tnum")
}

internal val LocalChatStyles = staticCompositionLocalOf<ChatStyles> { error("Missing chat styles") }

@Composable
internal fun SectionHeading(title: String, count: Int, first: Boolean = false, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
  Row(modifier.fillMaxWidth().padding(horizontal = 32.dp).padding(top = if (first) 0.dp else 10.dp)
    .heightIn(min = 35.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    Txt(title, Fast.type.section, Fast.colors.foregroundMuted)
    Txt(count.toString(), Fast.type.meta, Fast.colors.foregroundTertiary)
    Spacer(Modifier.weight(1f))
    action()
  }
}

@Composable
internal fun Modifier.groupRow(first: Boolean, last: Boolean, divider: Dp = 46.dp): Modifier {
  val shape = when {
    first && last -> singleRow
    first -> firstRow
    last -> lastRow
    else -> middleRow
  }
  val line = Fast.colors.separator
  return padding(horizontal = G.rootInset).clip(shape).background(Fast.colors.card)
    .then(if (first) Modifier else Modifier.drawBehind {
      drawLine(line, Offset(divider.toPx(), 0.5f), Offset(size.width, 0.5f), 1f)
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
  compact: Boolean,
  showComputer: Boolean,
  showProvider: Boolean,
) {
  countComposition("ThreadRow")
  val presses = remember { MutableInteractionSource() }
  ChatRowContent(row, modifier.groupRow(first, last, if (compact) 14.dp else 46.dp)
    .indication(presses, FastPressFeedback.Row).openGesture(row.ref, warm, open, menu, presses),
    artwork, compact, showComputer, showProvider)
}

@Composable
internal fun ChatRowContent(
  row: ThreadListRow,
  modifier: Modifier,
  artwork: (@Composable (ThreadListRow) -> Unit)? = null,
  compact: Boolean = false,
  showComputer: Boolean = true,
  showProvider: Boolean = true,
) {
  val colors = Fast.colors
  val styles = LocalChatStyles.current
  val computer = LocalHostLabels.current[row.ref.environmentId] ?: row.environmentLabel
  val status = remember(row.status, colors) { row.status.look(colors) }
  val instance = row.providerInstanceId
  val driver = if (instance == null) null else LocalDrivers.current[row.ref.environmentId]?.get(instance)
    ?: remember(instance) { instance.substringBefore(':') }
  Row(
    modifier.fillMaxWidth().then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .heightIn(min = if (compact) 44.dp else G.rowHeight)
      .padding(horizontal = G.rowPaddingHorizontal, vertical = G.rowPaddingVertical),
    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
  ) {
    if (!compact) Column(Modifier.width(G.projectIcon).align(Alignment.Top).padding(top = 2.dp),
      horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(11.dp)) {
      Box(Modifier.size(G.projectIcon).clip(projectShape)) {
        when {
          artwork != null -> artwork(row)
          row.projectTitle.isBlank() -> Icon(Glyphs.Message, colors.iconMuted, 16.dp)
          else -> ProjectChip(row.projectTitle)
        }
      }
      if (row.unread) Dot(colors.primaryText, 8.dp, Modifier.semantics { contentDescription = "Unread" })
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Txt(row.displayTitle(), styles.title, colors.foreground, Modifier.weight(1f), maxLines = 1)
        if (compact && row.unread) Dot(colors.primaryText, 7.dp)
        if (status != null && row.status != RowStatus.Done) {
          Icon(status.glyph, status.color, 14.dp, Modifier.semantics { contentDescription = status.label })
        }
        when {
          row.status == RowStatus.Approval -> Txt("Approval", styles.section, colors.warningForeground, maxLines = 1)
          status == null || status.timed || row.status == RowStatus.Done || row.section == ThreadListSection.Snoozed -> RowTime(row, status?.timed == true)
        }
        if (compact && showProvider && driver != null) ProviderMark(driver, size = 14.dp)
      }
      if (!compact) Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showComputer && !computer.isNullOrBlank()) ComputerIcon(computer, small = true)
        Txt(if (showComputer && !computer.isNullOrBlank()) computer else row.projectTitle,
          styles.meta, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
        if (showProvider && driver != null) ProviderMark(driver, size = 14.dp)
      }
    }
  }
}

@Composable
private fun RowTime(row: ThreadListRow, timed: Boolean) {
  val now = LocalTicker.current.coarse.value
  val until = row.snoozedUntilEpochMs
  val since = row.statusSinceEpochMs
  val time = when {
    row.snoozedIndefinitely -> "∞"
    until != null -> Format.relative(now, until)
    since != null && timed -> Format.elapsed(since, LocalTicker.current.now.value)
    else -> Format.relative(row.settledAtEpochMs ?: row.updatedAtEpochMs, now)
  }
  Txt(time, LocalChatStyles.current.time, Fast.colors.foregroundMuted, maxLines = 1)
}
