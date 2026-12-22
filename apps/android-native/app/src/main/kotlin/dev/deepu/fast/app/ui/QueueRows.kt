package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex
import dev.deepu.fast.app.images.QueuedThumb
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.QueuedMessage
import kotlin.math.roundToInt

/** What a person can do with the messages that wait. */
class QueueActions(
  val onResume: () -> Unit,
  val onEdit: (QueuedMessage) -> Unit,
  val onSendNow: (QueuedMessage) -> Unit,
  val onRemove: (QueuedMessage) -> Unit,
  /** Puts the first in front of the second, or last. */
  val onMove: (QueuedMessage, QueuedMessage?) -> Unit,
  val onRetry: (OperationModel) -> Unit,
  val onDiscard: (OperationModel) -> Unit,
)

/** [message] let go at another place: in front of [before], or last. [order] is the queue then. */
internal class Drop(val message: QueuedMessage, val before: QueuedMessage?, val order: List<QueuedMessage>)

/** Null when [steps] rows from where the message of [run] is, it is still there. */
internal fun List<QueuedMessage>.drop(run: RunId, steps: Int): Drop? {
  val from = indexOfFirst { it.run == run }
  if (from < 0) return null
  val to = (from + steps).coerceIn(indices)
  if (to == from) return null
  val rest = filterIndexed { index, _ -> index != from }
  return Drop(this[from], rest.getOrNull(to), rest.toMutableList().apply { add(to, this@drop[from]) })
}

@Composable
fun QueueView(queue: QueueModel, listMaxHeight: Dp, author: @Composable (MessageAuthor) -> AuthorLine, actions: QueueActions) {
  val theme = Fast.theme
  val colors = theme.colors
  Column {
    if (queue.held && queue.messages.isNotEmpty()) {
      Row(Modifier.heightIn(min = theme.size.workRowMinHeight), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
        Txt(Words.queue(queue), theme.type.labelMedium, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
        if (queue.resume == null) Txt("Resume", theme.type.labelMedium, colors.primaryText, Modifier.tap(onClick = actions.onResume).padding(vertical = theme.space.unit * 2), maxLines = 1)
      }
    }
    queue.resume?.let { OperationLine(it, actions.onRetry, actions.onDiscard) }
    if (queue.messages.isNotEmpty()) QueuedMessages(queue, listMaxHeight, author, actions)
  }
}

@Composable
private fun QueuedMessages(queue: QueueModel, maxHeight: Dp, author: @Composable (MessageAuthor) -> AuthorLine, actions: QueueActions) {
  var shown by remember(queue.messages) { mutableStateOf(queue.messages) }
  val messages = shown
  val act by rememberUpdatedState(actions)
  var dragged by remember { mutableStateOf<RunId?>(null) }
  var offset by remember { mutableFloatStateOf(0f) }
  val theme = Fast.theme
  val density = LocalDensity.current
  val rowHeight = with(density) { maxOf(theme.size.queueRow, (theme.type.footnote.lineHeight.toPx() + theme.type.label.lineHeight.toPx()).toDp() + theme.space.unit) }
  val rowPx = with(density) { rowHeight.toPx() }
  val haptics = LocalHapticFeedback.current
  LazyColumn(Modifier.fillMaxWidth().heightIn(max = maxOf(maxHeight, rowHeight))) {
    itemsIndexed(messages, key = { _, message -> message.run.value }) { index, message ->
      val run = message.run
      val handle =
        if (messages.size < 2 || message.operation != null) null
        else
          Modifier
            .pointerInput(run) {
              detectVerticalDragGestures(
                onDragStart = {
                  haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                  offset = 0f
                  dragged = run
                },
                onDragEnd = {
                  shown.drop(run, (offset / rowPx).roundToInt())?.let { drop ->
                    shown = drop.order
                    act.onMove(drop.message, drop.before)
                  }
                  dragged = null
                },
                onDragCancel = { dragged = null },
              ) { change, by ->
                change.consume()
                offset += by
              }
            }
            .semantics {
              contentDescription = "Reorder"
              customActions =
                listOfNotNull(
                  if (index == 0) null else CustomAccessibilityAction("Move up") { shown.drop(run, -1)?.let { act.onMove(it.message, it.before) } != null },
                  if (index == messages.lastIndex) null else CustomAccessibilityAction("Move down") { shown.drop(run, 1)?.let { act.onMove(it.message, it.before) } != null },
                )
            }
      val from = messages.indexOfFirst { it.run == dragged }
      QueuedRow(
        message,
        sends = !queue.stopping,
        author = author,
        actions = actions,
        handle = handle,
        modifier =
          Modifier
            .zIndex(if (dragged == run) 1f else 0f)
            .graphicsLayer {
              translationY =
                when {
                  from < 0 -> 0f
                  index == from -> offset
                  else -> makesRoom(index, from, (from + (offset / rowPx).roundToInt()).coerceIn(messages.indices)) * rowPx
                }
            }
            .then(if (dragged == run) Modifier.background(theme.colors.composerSurface, theme.radius.fieldShape) else Modifier)
            .height(rowHeight),
      )
    }
  }
}

/** On the way with nothing to say about it. */
private val OperationModel.isQuiet: Boolean
  get() = phase == OperationPhase.Sending || phase == OperationPhase.Sent

/** How many rows [index] steps aside while the row at [from] is held over [to]. */
private fun makesRoom(index: Int, from: Int, to: Int): Int =
  when (index) {
    in from + 1..to -> -1
    in to until from -> 1
    else -> 0
  }

@Composable
private fun QueuedRow(message: QueuedMessage, sends: Boolean, author: @Composable (MessageAuthor) -> AuthorLine, actions: QueueActions, handle: Modifier?, modifier: Modifier) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val operation = message.operation
  Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    if (handle != null) Box(handle.size(theme.size.icon + theme.space.unit, theme.size.queueRow), contentAlignment = Alignment.Center) { Icon(Glyphs.Grip, colors.iconMuted, theme.size.iconSmall) }
    message.images.firstOrNull { it.isImage }?.let { QueuedThumb(message.messageId, it, theme.size.queueThumb) }
    Column(
      Modifier
        .weight(1f)
        .clickable(interactionSource = null, indication = null, enabled = message.canEdit && !message.isLeaving, onClickLabel = "Edit", role = Role.Button) { actions.onEdit(message) }
        .fillMaxHeight(),
      verticalArrangement = Arrangement.Center,
    ) {
      Txt(Words.queuedLine(message), type.footnote, colors.foreground, maxLines = 1)
      val under = listOfNotNull(message.author?.let { author(it).text }, message.model, operation?.takeUnless { it.isQuiet }?.let(Words::phase)).joinToString(" · ")
      if (under.isNotEmpty()) Txt(under, type.label, if (operation?.canRetry == true) colors.dangerForeground else colors.foregroundMuted, maxLines = 1)
    }
    if (operation == null) {
      if (sends) IconButton(Glyphs.ArrowUp, "Send this now", onClick = { actions.onSendNow(message) }, tint = colors.icon, iconSize = theme.size.projectIcon, modifier = Modifier.size(theme.size.composerRow))
      IconButton(Glyphs.Close, "Take out of the queue", onClick = { actions.onRemove(message) }, tint = colors.icon, iconSize = theme.size.projectIcon, modifier = Modifier.size(theme.size.composerRow))
    } else {
      if (operation.canRetry) IconButton(Glyphs.Refresh, "Retry", onClick = { actions.onRetry(operation) }, tint = colors.icon, iconSize = theme.size.projectIcon, modifier = Modifier.size(theme.size.composerRow))
      if (operation.canDiscard) IconButton(Glyphs.Close, Words.forget(operation), onClick = { actions.onDiscard(operation) }, tint = colors.icon, iconSize = theme.size.projectIcon, modifier = Modifier.size(theme.size.composerRow))
    }
  }
}
