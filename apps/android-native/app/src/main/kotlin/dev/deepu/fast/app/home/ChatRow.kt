package dev.deepu.fast.app.home

import dev.deepu.fast.app.settings.Personalization
import dev.deepu.fast.app.settings.RowField
import dev.deepu.fast.app.settings.defaultLines
import dev.deepu.fast.app.review.linkedPulls
import org.json.JSONArray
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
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
  val dark = Fast.colors.isDark
  return padding(horizontal = G.rootInset).clip(shape).background(Fast.colors.card).drawWithCache {
    val width = 0.65.dp.roundToPx().coerceAtLeast(1).toFloat()
    val radius = G.groupRadius.toPx()
    val top = if (first) 0f else -radius
    val bottom = if (last) size.height else size.height + radius
    val stroke = Stroke(width * 2)
    onDrawBehind {
      if (dark) drawRoundRect(
        Color(0x10FFFFFF), Offset(0f, top), Size(size.width, bottom - top), CornerRadius(radius), style = stroke,
      )
      if (!first) drawLine(line, Offset(divider.toPx(), width / 2), Offset(size.width, width / 2), width)
    }
  }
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
  personalization: Personalization,
) {
  countComposition("ThreadRow")
  val presses = remember { MutableInteractionSource() }
  ChatRowContent(row, modifier.groupRow(first, last, if (compact) 14.dp else 46.dp)
    .indication(presses, FastPressFeedback.Row).openGesture(row.ref, warm, open, menu, presses),
    artwork, compact, showComputer && personalization.multiple, showProvider, personalization)
}

@Composable
internal fun ChatRowContent(
  row: ThreadListRow,
  modifier: Modifier,
  artwork: (@Composable (ThreadListRow) -> Unit)? = null,
  compact: Boolean = false,
  showComputer: Boolean = true,
  showProvider: Boolean = true,
  personalization: Personalization? = null,
) {
  val colors = Fast.colors
  val styles = LocalChatStyles.current
  val computer = LocalHostLabels.current[row.ref.environmentId] ?: row.environmentLabel
  val status = remember(row.status, colors) { row.status.look(colors) }
  val instance = row.providerInstanceId
  val driver = if (instance == null) null else LocalDrivers.current[row.ref.environmentId]?.get(instance)
    ?: remember(instance) { instance.substringBefore(':') }
  val pull = remember(row.ref, row.pullRequests) {
    row.pullRequests?.let { raw ->
      runCatching { linkedPulls(row.ref, raw).joinToString { "#${it.key.number}" }.ifBlank { null } }.getOrNull()
    }
  }
  if (personalization != null && personalization.lines != defaultLines) {
    val issues = remember(row.issues) {
      row.issues?.let { raw ->
        runCatching {
          val array = JSONArray(raw)
          (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("key")?.takeIf(String::isNotBlank) }
            .joinToString().ifBlank { null }
        }.getOrNull()
      }
    }
    val branch = remember(row.branch, row.worktreePath) {
      listOfNotNull(row.branch, row.worktreePath?.substringAfterLast('/')).distinct().joinToString(" · ").ifBlank { null }
    }
    Column(modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = G.rowPaddingHorizontal, vertical = G.rowPaddingVertical)
      .then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      var drawn = false
      for (index in 0..2) {
        val fields = personalization.lines[index]
        if (fields.isEmpty()) continue
        val visible = fields.filter {
          when (it) {
            RowField.Environment -> showComputer && !computer.isNullOrBlank()
            RowField.Agent -> showProvider && driver != null
            RowField.Project -> row.projectTitle.isNotBlank()
            RowField.Pull -> pull != null
            RowField.Issues -> issues != null
            RowField.Branch -> branch != null
            RowField.Subagents -> row.runningSubagentCount > 0
            else -> true
          }
        }
        val hasContent = visible.any { it != RowField.Spacer }
        if (!hasContent && !personalization.sameHeight) continue
        Row(Modifier.fillMaxWidth().heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          if (!drawn && hasContent && row.unread) Dot(colors.primaryText, 7.dp, Modifier.semantics { contentDescription = "Unread" })
          for (field in visible) when (field) {
            RowField.Title -> Txt(row.displayTitle(), styles.title, colors.foreground, Modifier.weight(1f), maxLines = 1)
            RowField.ProjectIcon -> Box(Modifier.size(G.projectIcon).clip(projectShape)) {
              if (artwork != null) artwork(row) else ProjectChip(row.projectTitle)
            }
            RowField.Agent -> ProviderMark(checkNotNull(driver), size = 14.dp)
            RowField.Spacer -> Spacer(Modifier.weight(1f))
            RowField.Time -> {
              if (status != null && row.status != RowStatus.Done) {
                Icon(status.glyph, status.color, 14.dp, Modifier.semantics { contentDescription = status.label })
              }
              RowTime(row, status?.timed == true)
            }
            else -> {
              val text = when (field) {
                RowField.Environment -> computer.orEmpty()
                RowField.Project -> row.projectTitle
                RowField.Branch -> branch.orEmpty()
                RowField.Subagents -> "${row.runningSubagentCount} running"
                RowField.Pull -> pull.orEmpty()
                else -> issues.orEmpty()
              }
              Txt(text, styles.meta, colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 1)
            }
          }
        }
        drawn = drawn || hasContent
      }
      if (!drawn) Txt(row.displayTitle(), styles.title, colors.foreground, maxLines = 1)
    }
    return
  }
  val showMeta = !compact && (personalization?.sameHeight != false || showComputer && !computer.isNullOrBlank() ||
    showProvider && driver != null || pull != null)
  Row(
    modifier.fillMaxWidth().then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .heightIn(min = if (showMeta) G.rowHeight else 44.dp)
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
      if (showMeta) Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showComputer && !computer.isNullOrBlank()) ComputerIcon(computer, small = true)
        if (showComputer && !computer.isNullOrBlank()) {
          Txt(computer, styles.meta, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
        } else Spacer(Modifier.weight(1f))
        if (pull != null) Txt(pull, styles.meta, colors.foregroundMuted, Modifier.widthIn(max = 100.dp), maxLines = 1)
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
    since != null && timed -> rowElapsed(since, LocalTicker.current.now.value)
    else -> Format.relative(row.settledAtEpochMs ?: row.updatedAtEpochMs, now)
  }
  Txt(time, LocalChatStyles.current.time, Fast.colors.foregroundMuted, maxLines = 1)
}
