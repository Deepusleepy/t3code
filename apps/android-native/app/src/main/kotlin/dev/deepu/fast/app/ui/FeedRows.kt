package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.MdBlock
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind

val LocalIs24Hour = compositionLocalOf { false }

private const val COLLAPSIBLE_USER_CHARS = 700
private const val COLLAPSED_USER_LINES = 8

@Composable
fun UserBubble(row: UserMessageRow, groupedWithNext: Boolean, expanded: Boolean, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val space = theme.space
  val type = theme.type
  val collapsible = row.text.length > COLLAPSIBLE_USER_CHARS
  Box(Modifier.fillMaxWidth().padding(bottom = if (groupedWithNext) space.userRowGapGrouped else space.userRowGap), contentAlignment = Alignment.TopEnd) {
    Column(Modifier.fillMaxWidth(theme.size.userBubbleMaxFraction), horizontalAlignment = Alignment.End) {
      Column(
        Modifier
          .background(colors.userBubble, RoundedCornerShape(theme.radius.bubble))
          .padding(horizontal = space.userBubblePadH, vertical = space.userBubblePadV)
      ) {
        Txt(
          row.text,
          type.body,
          colors.userBubbleForeground,
          maxLines = if (collapsible && !expanded) COLLAPSED_USER_LINES else Int.MAX_VALUE,
        )
        if (row.attachments.isNotEmpty()) {
          Txt(
            row.attachments.joinToString("  ") { it.name },
            type.label,
            colors.userBubbleForegroundMuted,
            Modifier.padding(top = space.unit),
            maxLines = 2,
          )
        }
        if (collapsible) {
          Txt(
            if (expanded) "Show less" else "Show full message",
            type.label.copy(fontWeight = type.medium),
            colors.userBubbleForegroundMuted,
            Modifier.align(Alignment.End).padding(top = space.unit * 1.5f).tap { onToggle(row.key) },
          )
        }
      }
      val is24Hour = LocalIs24Hour.current
      val time =
        when (row.delivery) {
          Delivery.Pending -> "Pending"
          Delivery.Queued -> "Queued"
          Delivery.Failed -> "Not sent"
          Delivery.Sent ->
            remember(row.sentAtEpochMs, is24Hour) { Format.messageTime(row.sentAtEpochMs, System.currentTimeMillis(), is24Hour) }
        }
      Txt(
        time,
        type.label.copy(fontWeight = type.medium),
        if (row.delivery == Delivery.Failed) colors.dangerForeground else colors.foregroundMuted,
        Modifier.padding(top = space.unit, end = space.unit / 2),
        maxLines = 1,
      )
    }
  }
}

@Composable
fun AssistantMessage(row: AssistantMessageRow, final: Boolean) {
  val theme = Fast.theme
  val palette = remember(theme.colors) { theme.colors.assistantMarkdown() }
  MarkdownBlocks(
    row.blocks,
    palette,
    Modifier
      .fillMaxWidth()
      .padding(horizontal = theme.space.assistantPadH)
      .padding(bottom = if (final && !row.streaming) theme.space.assistantGapFinal else theme.space.assistantGap),
  )
}

@Composable
fun AssistantBlock(block: MdBlock, first: Boolean, last: Boolean, final: Boolean) {
  val theme = Fast.theme
  val palette = remember(theme.colors) { theme.colors.assistantMarkdown() }
  Box(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = theme.space.assistantPadH)
      .padding(
        top = if (first) 0.dp else theme.space.blockGap,
        bottom = if (!last) 0.dp else if (final) theme.space.assistantGapFinal else theme.space.assistantGap,
      )
  ) {
    MarkdownBlock(block, palette)
  }
}

@Composable
fun RunFold(row: RunFoldRow, expanded: Boolean, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val style = type.footnote.copy(fontWeight = type.medium)
  Row(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit)
      .heightIn(min = theme.size.foldRowMinHeight)
      .drawBehind {
        val line = theme.size.hairline.toPx()
        drawRect(colors.borderSubtle, Offset(0f, size.height - line), Size(size.width, line))
      }
      .tap { onToggle(row.key) }
      .padding(horizontal = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    when (row.kind) {
      FoldKind.Working -> {
        val now = LocalTicker.current.now.value
        Txt("Working for " + Format.elapsed(row.startedAtEpochMs ?: now, now), style, colors.foregroundMuted, maxLines = 1)
      }
      FoldKind.Pending -> Txt("Pending", style, colors.foregroundMuted, maxLines = 1)
      else -> {
        val duration = Format.elapsed(row.startedAtEpochMs ?: 0, row.endedAtEpochMs ?: row.startedAtEpochMs ?: 0)
        val label =
          when (row.kind) {
            FoldKind.Stopped -> "You stopped after $duration"
            FoldKind.Continued -> "Continued for $duration"
            else -> "Worked for $duration"
          }
        Txt(label, style, colors.foregroundMuted, maxLines = 1)
      }
    }
    Icon(if (expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
    Box(Modifier.weight(1f))
    if (row.agentCount > 0) {
      Txt(
        if (row.agentCount == 1) "1 agent" else "${row.agentCount} agents",
        type.footnote,
        colors.foregroundMuted,
        maxLines = 1,
      )
    }
  }
}

fun WorkKind.glyph(): Glyph =
  when (this) {
    WorkKind.Command -> Glyphs.Terminal
    WorkKind.Edit -> Glyphs.Pencil
    WorkKind.Read -> Glyphs.Eye
    WorkKind.Search -> Glyphs.Search
    WorkKind.Web -> Glyphs.Globe
    WorkKind.Agent -> Glyphs.Robot
    WorkKind.Tool -> Glyphs.Tool
    WorkKind.Warning -> Glyphs.Close
    WorkKind.Alert -> Glyphs.AlertCircle
    WorkKind.Message -> Glyphs.Message
    WorkKind.Reasoning -> Glyphs.Sparkle
  }

@Composable
private fun WorkLine(
  glyph: Glyph,
  label: String,
  live: Boolean,
  failed: Boolean,
  chevron: Boolean?,
  onClick: (() -> Unit)?,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val labelStyle = if (failed) type.footnote.copy(fontWeight = type.medium) else type.footnote
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = theme.size.workRowMinHeight)
      .then(if (onClick != null) Modifier.tap(onClick = onClick) else Modifier)
      .padding(horizontal = theme.space.unit / 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f),
  ) {
    Box(Modifier.size(theme.size.workIconSlot), contentAlignment = Alignment.Center) {
      Icon(glyph, if (failed) colors.statusRose else colors.iconMuted, theme.size.iconCode)
    }
    Box(Modifier.weight(1f)) {
      if (live) ShimmerText(label, labelStyle)
      else Txt(label, labelStyle, if (failed) colors.statusRose else colors.foregroundMuted, maxLines = 1)
    }
    if (failed) Icon(Glyphs.Close, colors.dangerForeground.copy(alpha = 0.4f), theme.size.iconTiny)
    if (chevron != null) Icon(if (chevron) Glyphs.ChevronUp else Glyphs.ChevronDown, colors.iconMuted, theme.size.iconTiny)
  }
}

@Composable
fun WorkGroup(row: WorkGroupRow, expanded: Set<String>, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  Column(Modifier.fillMaxWidth().padding(bottom = theme.space.unit)) {
    if (row.entries.size == 1) {
      WorkEntryView(row.entries[0], expanded, onToggle)
    } else {
      val open = row.key in expanded
      WorkLine(
        glyph = row.entries.firstOrNull()?.kind?.glyph() ?: Glyphs.Tool,
        label = row.summary,
        live = row.live,
        failed = row.failed,
        chevron = open,
        onClick = { onToggle(row.key) },
      )
      if (open) {
        Column(
          Modifier.heightIn(max = theme.size.workGroupMaxHeight).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(theme.size.hairline),
        ) {
          for (entry in row.entries) WorkEntryView(entry, expanded, onToggle)
        }
      }
    }
  }
}

@Composable
private fun WorkEntryView(entry: WorkEntry, expanded: Set<String>, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  val key = "entry:" + entry.itemId.value
  val detail = entry.detail
  val open = key in expanded
  WorkLine(
    glyph = entry.kind.glyph(),
    label = entry.label,
    live = entry.live,
    failed = entry.failed,
    chevron = if (detail != null) open else null,
    onClick = if (detail != null) ({ onToggle(key) }) else null,
  )
  if (detail != null && open) {
    val type = theme.type
    Column(
      Modifier
        .padding(start = theme.size.workIconSlot + theme.space.unit * 2, bottom = theme.space.unit)
        .heightIn(max = theme.size.detailMaxHeight)
        .verticalScroll(rememberScrollState())
    ) {
      Txt(detail, type.caption.copy(fontFamily = type.mono), theme.colors.foregroundMuted)
      val exit = entry.exitCode
      if (entry.failed && exit != null) {
        Txt("exit $exit", type.caption, theme.colors.dangerForeground)
      }
    }
  }
}

@Composable
fun Reasoning(row: ReasoningRow, expanded: Boolean, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  val type = theme.type
  Column(Modifier.fillMaxWidth().padding(bottom = theme.space.unit)) {
    WorkLine(
      glyph = Glyphs.Sparkle,
      label = if (row.streaming) "Thinking" else "Thought",
      live = row.streaming,
      failed = false,
      chevron = expanded,
      onClick = { onToggle(row.key) },
    )
    if (expanded || row.streaming) {
      Txt(
        row.text,
        type.footnote,
        theme.colors.foregroundMuted,
        Modifier.padding(start = theme.space.unit * 7, top = theme.space.unit / 2, bottom = theme.space.unit),
        maxLines = if (expanded) Int.MAX_VALUE else 4,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun Subagent(row: SubagentRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val (dot, label) =
    when (row.status) {
      SubagentStatus.Working -> colors.statusSky to "Working"
      SubagentStatus.Done -> colors.statusEmerald to "Done"
      SubagentStatus.Failed -> colors.statusRose to "Failed"
      SubagentStatus.Stopped -> colors.foregroundMuted to "Stopped"
    }
  Row(
    Modifier.fillMaxWidth().heightIn(min = theme.size.workRowMinHeight).padding(bottom = theme.space.unit),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Icon(Glyphs.Robot, colors.iconMuted, theme.size.iconSmall)
    Txt(row.title, type.footnote.copy(fontWeight = type.medium), colors.foreground, Modifier.weight(1f), maxLines = 1)
    val start = row.startedAtEpochMs
    if (start != null) {
      val end = row.endedAtEpochMs ?: LocalTicker.current.now.value
      Txt(Format.elapsed(start, end), type.label, colors.foregroundMuted, maxLines = 1)
    }
    Txt(label, type.label, colors.foregroundMuted, maxLines = 1)
    Dot(dot, theme.space.unit * 2)
  }
}

@Composable
fun PlanCard(row: PlanRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = RoundedCornerShape(theme.radius.card)
  val palette = remember(colors) { colors.assistantMarkdown() }
  Column(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit * 3)
      .background(colors.cardAlt, shape)
      .border(theme.size.hairline, colors.border, shape)
      .padding(theme.space.cardPad),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
  ) {
    Txt("Proposed plan", theme.type.body.copy(fontWeight = theme.type.bold), colors.foreground)
    MarkdownBlocks(row.blocks, palette)
  }
}

@Composable
fun ErrorLine(row: ErrorRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(Modifier.fillMaxWidth().padding(bottom = theme.space.unit)) {
    Row(
      Modifier.heightIn(min = theme.size.workRowMinHeight),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f),
    ) {
      Box(Modifier.size(theme.size.workIconSlot), contentAlignment = Alignment.Center) {
        Icon(Glyphs.AlertCircle, colors.statusRose, theme.size.iconCode)
      }
      Txt("Error", type.footnote.copy(fontWeight = type.medium), colors.statusRose, maxLines = 1)
    }
    Txt(row.message, type.footnote, colors.foreground, Modifier.padding(start = theme.space.unit * 7))
  }
}

@Composable
fun Notice(row: NoticeRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val color =
    when (row.level) {
      NoticeLevel.Info -> colors.foregroundMuted
      NoticeLevel.Warning -> colors.warningForeground
      NoticeLevel.Error -> colors.dangerForeground
    }
  Row(
    Modifier.fillMaxWidth().padding(vertical = theme.space.unit).padding(bottom = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Icon(Glyphs.AlertCircle, color, theme.size.iconStatus)
    Txt(row.text, theme.type.label.copy(fontWeight = theme.type.medium), color, Modifier.weight(1f))
  }
}

@Composable
fun ContextDivider(row: DividerRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val glyph =
    when (row.kind) {
      DividerKind.NewSession -> Glyphs.Refresh
      DividerKind.Compaction -> Glyphs.Compress
      else -> Glyphs.ChevronRight
    }
  val labelStyle = theme.type.label.copy(fontWeight = theme.type.medium)
  Row(
    Modifier.fillMaxWidth().padding(horizontal = theme.space.unit, vertical = theme.space.unit).padding(bottom = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    Rule(colors.separator, Modifier.weight(1f))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
      Icon(glyph, colors.iconMuted, theme.size.iconTiny)
      if (row.active) ShimmerText(row.label, labelStyle)
      else Txt(row.label, labelStyle, if (row.failed) colors.dangerForeground else colors.foregroundMuted, maxLines = 1)
    }
    Rule(colors.separator, Modifier.weight(1f))
  }
}

@Composable
private fun Rule(color: Color, modifier: Modifier) {
  Box(modifier.height(Fast.size.hairline).background(color))
}

@Composable
fun Unsupported(row: UnsupportedRow, onOpenWeb: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = RoundedCornerShape(theme.radius.small * 2)
  Row(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit * 2)
      .border(theme.size.hairline, colors.border, shape)
      .tap(onClick = onOpenWeb)
      .padding(theme.space.unit * 3),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    Icon(Glyphs.ExternalLink, colors.iconMuted, theme.size.iconSmall)
    Column(Modifier.weight(1f)) {
      Txt(row.title, theme.type.footnote.copy(fontWeight = theme.type.medium), colors.foreground, maxLines = 1)
      Txt("Open in web view", theme.type.label, colors.foregroundMuted, maxLines = 1)
    }
  }
}
