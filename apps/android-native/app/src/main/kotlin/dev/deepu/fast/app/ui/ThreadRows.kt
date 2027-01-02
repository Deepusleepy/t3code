package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import kotlinx.coroutines.withTimeoutOrNull

data class StatusLook(val glyph: Glyph, val label: String, val color: Color, val timed: Boolean)

internal val LocalDrivers = compositionLocalOf<Map<EnvironmentId, Map<String, String>>> { emptyMap() }

val LocalHostLabels = compositionLocalOf<Map<EnvironmentId, String>> { emptyMap() }

/** True while more than one host is paired, so a slim row names its host. */
val LocalManyHosts = compositionLocalOf { false }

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
@NonRestartableComposable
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
@NonRestartableComposable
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
@NonRestartableComposable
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
@NonRestartableComposable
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
