package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.deepu.fast.app.design.PressTakeover
import dev.deepu.fast.app.PerfMarks
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import kotlinx.coroutines.withTimeoutOrNull

data class StatusLook(val glyph: Glyph, val label: String, val color: Color, val timed: Boolean)

internal val LocalDrivers = staticCompositionLocalOf<Map<EnvironmentId, Map<String, String>>> { emptyMap() }

@Composable
private fun Provider(row: ThreadListRow) {
  val instance = row.providerInstanceId ?: return
  ProviderMark(LocalDrivers.current[row.ref.environmentId]?.get(instance) ?: instance.substringBefore(':'), size = Fast.size.iconTiny)
}

val LocalHostLabels = staticCompositionLocalOf<Map<EnvironmentId, String>> { emptyMap() }

/** True while more than one host is paired, so a slim row names its host. */
val LocalManyHosts = staticCompositionLocalOf { false }

private val approval = Glyph(
  "M12 2.5L20 5.5v6c0 5 -3.4 8.8 -8 10.3C7.4 20.3 4 16.5 4 11.5v-6z " +
    "M11 8a1 1 0 0 1 2 0v5a1 1 0 0 1 -2 0z M11 16.3a1 1 0 1 0 2 0a1 1 0 1 0 -2 0", true,
)
private val question = Glyph(
  "M2.5 12a9.5 9.5 0 1 0 19 0a9.5 9.5 0 1 0 -19 0 " +
    "M8.5 9.6a3.5 3.5 0 1 1 4.8 3.2q-.3 .2 -.3 1a1 1 0 0 1 -2 0q0 -2 1.6 -2.8a1.5 1.5 0 1 0 -2.1 -1.4a1 1 0 0 1 -2 0z " +
    "M11 16.8a1 1 0 1 0 2 0a1 1 0 1 0 -2 0", true,
)

fun RowStatus.look(colors: FastColors, busy: Boolean = false): StatusLook? =
  when (this) {
    RowStatus.Connecting -> StatusLook(Glyphs.WifiOff, "Connecting", colors.foregroundMuted, false)
    RowStatus.Approval -> StatusLook(approval, "Approval", colors.warningForeground, false)
    RowStatus.Input -> StatusLook(question, "Input", colors.statusIndigo, false)
    RowStatus.NeedsYou -> StatusLook(Glyphs.Person, "Needs you", colors.statusIndigo, false)
    RowStatus.Request -> StatusLook(Glyphs.Person, "Request", colors.statusFuchsia, false)
    RowStatus.Preparing -> StatusLook(Glyphs.Working, "Setting up", if (busy) colors.busyStatusSky else colors.statusSky, true)
    RowStatus.Working -> StatusLook(Glyphs.Working, "Working", if (busy) colors.busyStatusSky else colors.statusSky, true)
    RowStatus.Waiting -> StatusLook(Glyphs.Waiting, "Waiting", if (busy) colors.busyForegroundMuted else colors.foregroundMuted, true)
    RowStatus.Failed -> StatusLook(Glyphs.AlertCircle, "Failed", colors.dangerForeground, false)
    RowStatus.Limited -> StatusLook(Glyphs.AlertCircle, "Limited", colors.warningForeground, false)
    RowStatus.Done -> StatusLook(Glyphs.CheckCircle, "Done", colors.statusDone, false)
    RowStatus.Woke -> StatusLook(Glyphs.Clock, "Woke", colors.statusSky, false)
    RowStatus.Idle -> null
  }

internal fun rowElapsed(since: Long, now: Long) = Format.elapsed(since, now).removeSuffix(" 0s").removeSuffix(" 0m")

private fun RowStatus.isBusy() = this == RowStatus.Preparing || this == RowStatus.Working || this == RowStatus.Waiting

const val WARM_AFTER_MS = 30L

const val PENDING_ALPHA = 0.55f

fun Modifier.openGesture(ref: ThreadRef, warm: WarmHandles, onOpen: (ThreadRef) -> Unit, onLongPress: ((ThreadRef) -> Unit)? = null, presses: MutableInteractionSource? = null): Modifier =
  pointerInput(ref, warm, onOpen, onLongPress, presses) {
    detectTapGestures(
      onPress = {
        val press = if (presses == null) null else PressInteraction.Press(it).also(presses::tryEmit)
        PerfMarks.touchDown(ref)
        warm.touchDown(ref)
        val released = withTimeoutOrNull(WARM_AFTER_MS) { tryAwaitRelease() }
        val handle = if (released == null) warm.press(ref) else null
        val tapped = released ?: tryAwaitRelease()
        if (!tapped) {
          if (handle != null) warm.cancel(handle)
          warm.cancelTouch(ref)
        }
        if (press != null) presses?.tryEmit(if (tapped) PressInteraction.Release(press) else PressInteraction.Cancel(press))
      },
      onLongPress =
        onLongPress?.let { menu ->
          {
            presses?.tryEmit(PressTakeover)
            warm.clear()
            warm.cancelTouch(ref)
            menu(ref)
          }
        },
      onTap = { onOpen(ref) },
    )
  }

fun Modifier.opensThread(ref: ThreadRef, warm: WarmHandles, onOpen: (ThreadRef) -> Unit): Modifier =
  semantics(mergeDescendants = true) {
    role = Role.Button
    onClick {
      onOpen(ref)
      true
    }
  }
    .openGesture(ref, warm, onOpen)

fun ThreadListRow.displayTitle(): String = title ?: previewText ?: "Unconfirmed message"

@Composable
fun ProjectBadge(title: String, modifier: Modifier = Modifier, bg: Color = Fast.colors.groupedCard, fg: Color = Fast.colors.foregroundMuted) {
  val theme = Fast.theme
  Box(
    modifier.size(theme.size.projectIcon).background(bg, CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    Txt(
      title.firstOrNull()?.uppercase() ?: "?",
      theme.type.microBadge,
      fg,
      maxLines = 1,
    )
  }
}

@Composable
private fun StatusSlot(row: ThreadListRow, busy: Boolean) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val waiting = row.attention as? Attention.Waiting
  val look = if (waiting?.signals?.first()?.blocking == false) StatusLook(Glyphs.HelpCircle, "Question", colors.foregroundMuted, false)
    else row.status.look(colors, busy)
  if (look == null) {
    val now = LocalTicker.current.coarse.value
    Txt(Format.relative(row.updatedAtEpochMs, now), type.labelTnum, colors.foregroundTertiary, maxLines = 1)
    return
  }
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    Icon(look.glyph, look.color, theme.size.iconStatus)
    val since = row.statusSinceEpochMs
    val label =
      if (look.timed && since != null) {
        val now = LocalTicker.current.now.value
        look.label + " " + rowElapsed(since, now)
      } else look.label
    Txt(label, type.labelBoldTnum, look.color, maxLines = 1)
  }
}

@Composable
fun ThreadCardRow(row: ThreadListRow, warm: WarmHandles, onOpen: (ThreadRef) -> Unit, modifier: Modifier = Modifier, onLongPress: ((ThreadRef) -> Unit)? = null) {
  countComposition("ThreadRow")
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val space = theme.space
  val busy = row.status.isBusy()
  val recede = row.status == RowStatus.Idle && !row.unread
  val titleColor =
    when {
      busy -> colors.busyForeground
      recede -> colors.foregroundMuted
      else -> colors.foreground
    }
  val tertiaryColor = if (busy) colors.busyForegroundTertiary else colors.foregroundTertiary
  Column(
    modifier
      .fillMaxWidth()
      .padding(horizontal = space.rowOuterH, vertical = space.rowOuterV)
      .openGesture(row.ref, warm, onOpen, onLongPress)
      .then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .padding(horizontal = space.rowPadH, vertical = space.rowPadV)
  ) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(space.iconTextGap)) {
      Box {
        ProjectChip(row.projectTitle, Modifier.padding(top = space.unit / 2), theme.size.projectIcon)
        if (row.unread) Dot(colors.primaryText, space.unit * 1.5f, Modifier.align(Alignment.BottomCenter).offset(y = space.unit * 3))
      }
      Txt(
        row.displayTitle(),
        if (recede) type.body else type.bodyMedium,
        titleColor,
        Modifier.weight(1f),
        maxLines = 2,
      )
      Row(
        Modifier.heightIn(min = theme.size.projectIcon + space.unit),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(space.unit * 1.5f),
      ) {
        if (row.pinned) Icon(Glyphs.Pin, if (busy) colors.busyIconMuted else colors.iconMuted, theme.size.iconTiny)
        StatusSlot(row, busy)
      }
    }
    Row(
      Modifier
        .fillMaxWidth()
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
        val labels = LocalHostLabels.current
        val env = if (labels.isEmpty()) row.environmentLabel else labels[row.ref.environmentId] ?: row.environmentLabel
        if (env != null) Txt(env, type.label, tertiaryColor, Modifier.weight(1f), maxLines = 1)
        else Spacer(Modifier.weight(1f))
        Provider(row)
        val provider = row.providerLabel
        if (provider != null) {
          Txt(provider, type.label, tertiaryColor, Modifier.widthIn(max = theme.size.providerLabelMax), maxLines = 1)
        }
      }
    }
  }
}

@Composable
fun ThreadSlimRow(row: ThreadListRow, warm: WarmHandles, onOpen: (ThreadRef) -> Unit, modifier: Modifier = Modifier, onLongPress: ((ThreadRef) -> Unit)? = null) {
  countComposition("ThreadRow")
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val space = theme.space
  Row(
    modifier
      .fillMaxWidth()
      .padding(horizontal = space.rowOuterH, vertical = space.rowOuterV)
      .openGesture(row.ref, warm, onOpen, onLongPress)
      .then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .heightIn(min = theme.size.slimRowMinHeight)
      .padding(horizontal = space.rowPadH, vertical = space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(space.unit * 2),
  ) {
    ProjectChip(row.projectTitle, size = theme.size.projectIcon)
    Txt(row.displayTitle(), type.body, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    if (row.pinned) Icon(Glyphs.Pin, colors.iconMuted, theme.size.iconTiny)
    Provider(row)
    if (LocalManyHosts.current) {
      val labels = LocalHostLabels.current
      val env = labels[row.ref.environmentId] ?: row.environmentLabel
      if (env != null) Txt(env, type.label, colors.foregroundTertiary, Modifier.widthIn(max = theme.size.providerLabelMax), maxLines = 1)
    }
    val snoozedUntil = row.snoozedUntilEpochMs
    val mono = type.footnoteMonoTnum
    if (row.section == ThreadListSection.Snoozed && snoozedUntil != null) {
      Icon(Glyphs.Clock, colors.statusSky, theme.size.iconStatus)
      val label = if (row.snoozedIndefinitely) "∞" else Format.relative(LocalTicker.current.coarse.value, snoozedUntil)
      Txt(label, mono, colors.statusSky, maxLines = 1)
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
  val style = theme.type.chatRow
  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp)
      .heightIn(min = theme.size.touch)
      .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
      .tap(onClick = onToggle)
      .padding(horizontal = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Icon(if (label == "Snoozed") Glyphs.Clock else Glyphs.Archive, colors.iconMuted, 19.dp, strokeWidth = 1.65f)
    Txt(label, style, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    Txt(count.toString(), theme.type.inboxMeta, colors.foregroundMuted, maxLines = 1)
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
    Txt(label, theme.type.labelMedium, theme.colors.foregroundTertiary, maxLines = 1)
    Box(Modifier.weight(1f).height(theme.size.hairline).background(theme.colors.border))
  }
}

@Composable
fun ShowMoreFooter(count: Int, loading: Boolean = false, failed: Boolean = false, onClick: () -> Unit) {
  val theme = Fast.theme
  val label =
    when {
      loading -> "Loading older threads…"
      failed -> "Couldn't load older threads · Retry"
      else -> "Show $count more"
    }
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = theme.size.touch)
      .then(if (loading) Modifier else Modifier.tap(onClick = onClick))
      .padding(horizontal = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2.5f),
  ) {
    Icon(if (failed) Glyphs.AlertCircle else Glyphs.ChevronDown, theme.colors.foregroundMuted, theme.size.iconCode)
    Txt(label, theme.type.footnote, theme.colors.foregroundMuted, maxLines = 1)
  }
}
