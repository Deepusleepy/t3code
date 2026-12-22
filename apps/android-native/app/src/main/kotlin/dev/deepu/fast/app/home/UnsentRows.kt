package dev.deepu.fast.app.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.UnsentState
import dev.deepu.fast.core.newthread.UnsentThread
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.delay

/** What can be done to a new thread that is not on its host yet, and the one last discarded. */
@Stable
class UnsentThreads(private val core: T3Core, val open: (draft: String) -> Unit, val openThread: (ThreadRef) -> Unit) {
  var discarded by mutableStateOf<String?>(null)
    private set

  fun discard(draft: String) {
    if (core.throwAway(draft)) discarded = draft
  }

  fun takeBack() {
    discarded?.let(core::bringBack)
    discarded = null
  }

  fun leave(draft: String) {
    if (discarded == draft) discarded = null
  }

  fun retry(draft: String) {
    if (!core.startAgain(draft)) open(draft)
  }
}

fun LazyListScope.unsentRows(rows: List<UnsentThread>, unsent: UnsentThreads) {
  if (rows.isEmpty()) return
  item(key = "unsent", contentType = "unsent-title") { DividerHeader("Not started") }
  items(rows, key = { "unsent:${it.draft}" }, contentType = { "unsent" }) { UnsentRow(it, unsent) }
  item(key = "unsent-end", contentType = "unsent-end") { Spacer(Modifier.height(Fast.space.listTop)) }
}

@Composable
private fun UnsentRow(row: UnsentThread, unsent: UnsentThreads) {
  val theme = Fast.theme
  val colors = theme.colors
  val space = theme.space
  val context = LocalContext.current
  val state = row.state
  val failed = row.unsaved || state is UnsentState.Failed || state is UnsentState.Unreadable
  val underWay = state == UnsentState.Starting || state is UnsentState.Started
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(interactionSource = null, indication = null, enabled = state != UnsentState.Starting, role = Role.Button) {
        if (state is UnsentState.Started) unsent.openThread(state.ref) else unsent.open(row.draft)
      }
      .heightIn(min = theme.size.touch)
      .padding(start = space.rowOuterH + space.rowPadH, end = if (underWay) space.rowOuterH + space.rowPadH else space.rowOuterH),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(space.unit * 3),
  ) {
    Column(Modifier.weight(1f).padding(vertical = space.unit * 2), verticalArrangement = Arrangement.spacedBy(space.unit / 2)) {
      Txt(titleOf(row), theme.type.body, colors.foreground, maxLines = 1)
      val place = listOfNotNull(row.project, row.folder, row.host?.takeIf { LocalManyHosts.current })
      Txt((listOf(if (row.unsaved && state == UnsentState.Draft) "Draft not saved on this phone" else stateWords(state)) + place).joinToString(" · "), theme.type.label, if (failed) colors.dangerForeground else colors.foregroundMuted, maxLines = if (failed) 3 else 1)
    }
    when {
      state is UnsentState.Unreadable -> RowButton("Copy") { copyToClipboard(context, state.text) }
      state is UnsentState.Failed && state.reason != LaunchFailure.NotCleared -> RowButton("Retry") { unsent.retry(row.draft) }
    }
    if (!underWay) IconButton(Glyphs.Close, "Discard ${titleOf(row)}", onClick = { unsent.discard(row.draft) }, tint = colors.foregroundMuted, iconSize = theme.size.iconSmall)
  }
}

/** Says a draft was discarded, with Undo, for as long as it can be read. */
@Composable
fun DiscardedNote(unsent: UnsentThreads, modifier: Modifier = Modifier) {
  val draft = unsent.discarded ?: return
  val accessibility = LocalAccessibilityManager.current
  LaunchedEffect(draft) {
    delay(accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MS, containsText = true, containsControls = true)?.coerceAtMost(SHOWN_AT_MOST_MS) ?: SHOWN_MS)
    unsent.leave(draft)
  }
  NoteBar("Draft discarded", "Undo", unsent::takeBack, modifier)
}

/** One line over the screen with one thing to do about it. */
@Composable
fun NoteBar(text: String, action: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  Row(
    modifier
      .widthIn(max = theme.size.readableMaxWidth)
      .fillMaxWidth()
      .semantics { liveRegion = LiveRegionMode.Polite }
      .background(colors.card, theme.radius.cardShape)
      .border(theme.size.hairline, colors.border, theme.radius.cardShape)
      .heightIn(min = theme.size.touch)
      .padding(horizontal = theme.space.cardPad),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(text, theme.type.footnote, colors.foreground, Modifier.weight(1f).padding(vertical = theme.space.unit * 2), maxLines = 3)
    RowButton(action, onAction)
  }
}

@Composable
private fun RowButton(label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  Txt(label, theme.type.footnoteBold, theme.colors.primaryText, Modifier.clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick).padding(vertical = theme.space.unit * 3), maxLines = 1)
}

private fun titleOf(row: UnsentThread): String = row.line.ifBlank { if (row.images == 1) "1 image" else "${row.images} images" }

internal fun stateWords(state: UnsentState): String =
  when (state) {
    UnsentState.Draft -> "Draft"
    UnsentState.Starting -> "Starting…"
    is UnsentState.Started -> "Started"
    is UnsentState.Unreadable -> "Written by another version of this app. It cannot be started here"
    is UnsentState.Failed ->
      when (state.reason) {
        LaunchFailure.Offline -> "Host not reached"
        LaunchFailure.Changed -> "Something changed before it started"
        LaunchFailure.NotSaved -> "This phone could not save it"
        LaunchFailure.NotCleared -> "This phone could not discard it"
        LaunchFailure.ImagesFound -> "It has images you had not seen"
        LaunchFailure.ImagesUnread -> "Its images could not be read"
        LaunchFailure.NotPermitted -> "This phone may not start threads here"
        LaunchFailure.Refused -> state.message ?: "The host said no"
        LaunchFailure.Unconfirmed -> if (state.message != null) "May have started. Retry never starts it twice" else "No answer. Retry never starts it twice"
        LaunchFailure.Unreadable -> "The host's answer could not be read"
        LaunchFailure.ImageRefused -> "The host did not take an image"
        LaunchFailure.ImagesNotUploaded -> "Images could not be uploaded"
        LaunchFailure.DraftUnreadable -> "It cannot be read"
      }
  }

private const val SHOWN_MS = 5_000L

/** Core removes a discarded draft for good a little after this. */
private const val SHOWN_AT_MOST_MS = 12_000L
