package dev.deepu.fast.app.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import dev.deepu.fast.app.actions.ActionBar
import dev.deepu.fast.app.actions.Bar
import dev.deepu.fast.app.actions.BarButton
import dev.deepu.fast.app.actions.told
import dev.deepu.fast.app.newthread.SHARE_STUCK
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalManyHosts
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Pressable
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionId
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

  private var toldBefore = emptyList<ActionId>()

  fun discard(draft: String) {
    if (!core.throwAway(draft)) return
    toldBefore = core.actions.value.told()
    core.actions.value.done?.let { core.dismissAction(it.id) }
    discarded = draft
  }

  /** Newer news than the discarded draft takes its place. */
  internal fun yieldTo(told: List<ActionId>) {
    if (told.any { it !in toldBefore }) discarded = null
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

internal fun LazyListScope.unsentRows(rows: List<UnsentThread>, unsent: UnsentThreads, queue: LaunchQueue) {
  if (rows.isEmpty()) return
  item(key = "unsent", contentType = "unsent-title") { DividerHeader("Not started") }
  items(rows, key = { "unsent:${it.draft}" }, contentType = { "unsent" }) { UnsentRow(it, unsent, queue) }
  item(key = "unsent-end", contentType = "unsent-end") { Spacer(Modifier.height(Fast.space.listTop)) }
}

@Composable
private fun UnsentRow(row: UnsentThread, unsent: UnsentThreads, queue: LaunchQueue) {
  val theme = Fast.theme
  val colors = theme.colors
  val space = theme.space
  val context = LocalContext.current
  val state = row.state
  val queued = queue.queued(row.draft)
  val review = queue.review(row.draft)
  val status = when {
    row.unsaved && state == UnsentState.Draft -> "Draft not saved on this phone"
    review -> "Not sent · Review before starting"
    queued && row.draft in queue.preparing -> "Queued · Loading attachments"
    queued -> "Queued · Waiting for connection"
    else -> stateWords(state)
  }
  val failed = row.unsaved || review || (!queued && state is UnsentState.Failed) || state is UnsentState.Unreadable
  val underWay = state == UnsentState.Starting || state is UnsentState.Started
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(interactionSource = null, indication = null, enabled = state != UnsentState.Starting, role = Role.Button) {
        queue.cancel(row.draft)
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
      Txt((listOf(status) + place).joinToString(" · "), theme.type.label, if (failed) colors.dangerForeground else colors.foregroundMuted, maxLines = if (failed) 3 else 1)
    }
    when {
      queued -> Pressable({ queue.cancel(row.draft) }, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Txt("Unqueue", theme.type.footnoteBold, colors.primaryText, maxLines = 1)
      }
      state is UnsentState.Unreadable -> BarButton("Copy") { copyToClipboard(context, state.text) }
      !review && state is UnsentState.Failed && state.reason != LaunchFailure.NotCleared -> BarButton("Retry") { unsent.retry(row.draft) }
    }
    if (!underWay) IconButton(Glyphs.Close, "Discard ${titleOf(row)}", onClick = { queue.cancel(row.draft); unsent.discard(row.draft) }, tint = colors.foregroundMuted, iconSize = theme.size.iconSmall)
  }
}

/** Forgets that a draft was discarded once that was there long enough to read, whatever is on screen meanwhile. */
@Composable
fun HideDiscarded(unsent: UnsentThreads) {
  val draft = unsent.discarded ?: return
  val accessibility = LocalAccessibilityManager.current
  LaunchedEffect(draft) {
    delay(accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MS, containsText = true, containsControls = true)?.coerceAtMost(SHOWN_AT_MOST_MS) ?: SHOWN_MS)
    unsent.leave(draft)
  }
}

/** The one line over the list: the newest thing done to a thread or a draft, or else that a share is not stored yet. */
@Composable
fun HomeBar(core: T3Core, unsent: UnsentThreads, onTryShareAgain: (() -> Unit)?, modifier: Modifier = Modifier, onArchived: (() -> Unit)? = null) {
  val actions by core.actions.collectAsStateWithLifecycle()
  val told = remember(actions) { actions.told() }
  when {
    unsent.discarded != null -> {
      LaunchedEffect(told) { unsent.yieldTo(told) }
      Bar("Draft discarded", modifier) { BarButton("Undo", unsent::takeBack) }
    }
    told.isNotEmpty() -> ActionBar(core, modifier, onArchived = onArchived)
    onTryShareAgain != null -> Bar(SHARE_STUCK, modifier) { BarButton("Try again", onTryShareAgain) }
  }
}

private fun titleOf(row: UnsentThread): String = row.line.ifBlank { if (row.images == 1) "1 attachment" else "${row.images} attachments" }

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
        LaunchFailure.ImagesFound -> "It has attachments you had not seen"
        LaunchFailure.ImagesUnread -> "Its attachments could not be read"
        LaunchFailure.NotPermitted -> "This phone may not start threads here"
        LaunchFailure.Refused -> state.message ?: "The host said no"
        LaunchFailure.BaseRefused -> "Its branch is gone. Pick another one"
        LaunchFailure.Unconfirmed -> if (state.message != null) "May have started. Retry never starts it twice" else "No answer. Retry never starts it twice"
        LaunchFailure.Unreadable -> "The host's answer could not be read"
        LaunchFailure.ImageRefused -> "The host did not take an attachment"
        LaunchFailure.ImagesNotUploaded -> "Images could not be uploaded"
        LaunchFailure.DraftUnreadable -> "It cannot be read"
      }
  }

private const val SHOWN_MS = 5_000L

/** Core removes a discarded draft for good a little after this. */
private const val SHOWN_AT_MOST_MS = 12_000L
