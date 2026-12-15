package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection

data class StatusLook(val glyph: Glyph, val label: String, val color: Color, val timed: Boolean)

fun RowStatus.look(colors: FastColors): StatusLook? =
  when (this) {
    RowStatus.Connecting -> StatusLook(Glyphs.WifiOff, "Connecting", colors.foregroundMuted, false)
    RowStatus.Approval -> StatusLook(Glyphs.Shield, "Approval", colors.warningForeground, false)
    RowStatus.Input -> StatusLook(Glyphs.HelpCircle, "Input", colors.statusIndigo, false)
    RowStatus.NeedsYou -> StatusLook(Glyphs.Person, "Needs you", colors.statusIndigo, false)
    RowStatus.Request -> StatusLook(Glyphs.Person, "Request", colors.statusFuchsia, false)
    RowStatus.Preparing -> StatusLook(Glyphs.Working, "Setting up", colors.statusSky, true)
    RowStatus.Working -> StatusLook(Glyphs.Working, "Working", colors.statusSky, true)
    RowStatus.Waiting -> StatusLook(Glyphs.Waiting, "Waiting", colors.foregroundMuted, true)
    RowStatus.Failed -> StatusLook(Glyphs.AlertCircle, "Failed", colors.dangerForeground, false)
    RowStatus.Limited -> StatusLook(Glyphs.AlertCircle, "Limited", colors.warningForeground, false)
    RowStatus.Done -> StatusLook(Glyphs.CheckCircle, "Done", colors.statusDone, false)
    RowStatus.Woke -> StatusLook(Glyphs.Clock, "Woke", colors.statusSky, false)
    RowStatus.Idle -> null
  }

private fun RowStatus.isBusy() = this == RowStatus.Preparing || this == RowStatus.Working || this == RowStatus.Waiting

fun Modifier.openGesture(onPress: () -> Unit, onOpen: () -> Unit, key: Any): Modifier =
  pointerInput(key, onPress, onOpen) {
    detectTapGestures(
      onPress = {
        onPress()
        tryAwaitRelease()
      },
      onTap = { onOpen() },
    )
  }

@Composable
fun ProjectBadge(title: String, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  Box(
    modifier.size(theme.size.projectIcon).clip(CircleShape).background(theme.colors.groupedCard),
    contentAlignment = Alignment.Center,
  ) {
    Txt(
      title.firstOrNull()?.uppercase() ?: "?",
      theme.type.micro.copy(fontWeight = theme.type.bold, textAlign = TextAlign.Center),
      theme.colors.foregroundMuted,
      maxLines = 1,
    )
  }
}

@Composable
private fun StatusSlot(row: ThreadListRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val look = row.status.look(colors)
  if (look == null) {
    val now = LocalTicker.current.coarse.value
    Txt(Format.relative(row.updatedAtEpochMs, now), type.label.copy(fontFeatureSettings = "tnum"), colors.foregroundTertiary, maxLines = 1)
    return
  }
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    Icon(look.glyph, look.color, theme.size.iconStatus)
    val since = row.statusSinceEpochMs
    val label =
      if (look.timed && since != null) {
        val now = LocalTicker.current.now.value
        look.label + " " + Format.elapsed(since, now)
      } else look.label
    Txt(label, type.label.copy(fontWeight = type.bold, fontFeatureSettings = "tnum"), look.color, maxLines = 1)
  }
}

@Composable
fun ThreadCardRow(row: ThreadListRow, onPrefetch: () -> Unit, onOpen: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val space = theme.space
  val recede = row.status == RowStatus.Idle && !row.unread
  Box(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = space.rowOuterH, vertical = space.rowOuterV)
      .clip(RoundedCornerShape(theme.radius.row))
      .background(colors.screen)
      .openGesture(onPrefetch, onOpen, row.ref)
      .alpha(if (row.status.isBusy()) theme.motion.busyRowAlpha else 1f)
      .padding(horizontal = space.rowPadH, vertical = space.rowPadV)
  ) {
    Column {
      Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(space.iconTextGap)) {
        ProjectBadge(row.projectTitle, Modifier.padding(top = space.unit / 2))
        Txt(
          row.title,
          type.body.copy(fontWeight = if (recede) type.regular else type.medium),
          if (recede) colors.foregroundMuted else colors.foreground,
          Modifier.weight(1f),
          maxLines = 2,
        )
        Row(
          Modifier.heightIn(min = theme.size.projectIcon + space.unit),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(space.unit * 1.5f),
        ) {
          if (row.pinned) Icon(Glyphs.Pin, colors.iconMuted, theme.size.iconTiny)
          StatusSlot(row)
        }
      }
      Row(
        Modifier
          .padding(top = space.rowLineGap, start = theme.size.projectIcon + space.iconTextGap)
          .heightIn(min = theme.size.iconStatus + space.unit),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(space.unit * 1.5f),
      ) {
        val error = row.errorText
        if (error != null && (row.status == RowStatus.Failed || row.status == RowStatus.Limited)) {
          Txt(
            error,
            type.label,
            if (row.status == RowStatus.Failed) colors.dangerForeground else colors.warningForeground,
            Modifier.weight(1f),
            maxLines = 1,
          )
        } else {
          val env = row.environmentLabel
          if (env != null) Txt(env, type.label, colors.foregroundTertiary, maxLines = 1)
          Box(Modifier.weight(1f))
          val provider = row.providerLabel
          if (provider != null) {
            Txt(provider, type.label, colors.foregroundTertiary, Modifier.widthIn(max = theme.size.providerLabelMax), maxLines = 1)
          }
        }
      }
    }
  }
}

@Composable
fun ThreadSlimRow(row: ThreadListRow, onPrefetch: () -> Unit, onOpen: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val space = theme.space
  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = space.rowOuterH, vertical = space.rowOuterV)
      .clip(RoundedCornerShape(theme.radius.row))
      .openGesture(onPrefetch, onOpen, row.ref)
      .heightIn(min = theme.size.slimRowMinHeight)
      .padding(horizontal = space.rowPadH, vertical = space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(space.unit * 2),
  ) {
    ProjectBadge(row.projectTitle, Modifier.alpha(theme.motion.slimIconAlpha))
    Txt(row.title, type.body, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    if (row.pinned) Icon(Glyphs.Pin, colors.iconMuted, theme.size.iconTiny)
    val snoozedUntil = row.snoozedUntilEpochMs
    val mono = type.footnote.copy(fontFamily = type.mono, fontFeatureSettings = "tnum")
    if (row.section == ThreadListSection.Snoozed && snoozedUntil != null) {
      Icon(Glyphs.Clock, colors.statusSky, theme.size.iconStatus)
      val now = LocalTicker.current.coarse.value
      Txt(Format.relative(now, snoozedUntil), mono, colors.statusSky, maxLines = 1)
    } else {
      val now = LocalTicker.current.coarse.value
      Txt(Format.relative(row.settledAtEpochMs ?: row.updatedAtEpochMs, now), mono, colors.foregroundTertiary, maxLines = 1)
    }
  }
}

@Composable
fun ShelfHeader(label: String, count: Int, expanded: Boolean, onToggle: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val style = theme.type.label.copy(fontWeight = theme.type.medium)
  Row(
    Modifier
      .fillMaxWidth()
      .padding(top = theme.space.unit * 2)
      .heightIn(min = theme.size.touch)
      .tap(onClick = onToggle)
      .padding(horizontal = theme.space.unit * 5),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Txt(label, style, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    Txt(count.toString(), style.copy(fontFeatureSettings = "tnum"), colors.foregroundMuted, maxLines = 1)
    Icon(if (expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, colors.foregroundMuted, theme.size.iconTiny)
  }
}

@Composable
fun DividerHeader(label: String) {
  val theme = Fast.theme
  Row(
    Modifier.fillMaxWidth().padding(top = theme.space.unit * 4, bottom = theme.space.unit * 1.5f).padding(horizontal = theme.space.unit * 5),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2.5f),
  ) {
    Txt(label, theme.type.label.copy(fontWeight = theme.type.medium), theme.colors.foregroundTertiary, maxLines = 1)
    Box(Modifier.weight(1f).height(theme.size.hairline).background(theme.colors.border))
  }
}

@Composable
fun ShowMoreFooter(count: Int, onClick: () -> Unit) {
  val theme = Fast.theme
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = theme.size.touch)
      .tap(onClick = onClick)
      .padding(horizontal = theme.space.unit * 5),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2.5f),
  ) {
    Icon(Glyphs.ChevronDown, theme.colors.foregroundMuted, theme.size.iconCode)
    Txt("Show $count more", theme.type.footnote, theme.colors.foregroundMuted, maxLines = 1)
  }
}
