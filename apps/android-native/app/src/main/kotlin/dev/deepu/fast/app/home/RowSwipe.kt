package dev.deepu.fast.app.home

import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.AssistantMessageRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.deepu.fast.app.ui.copyToClipboard
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.actions.MenuStep
import dev.deepu.fast.app.actions.leadGlyph
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.LocalFastTheme
import dev.deepu.fast.app.theme.drawGlyph
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.runtime.T3Core
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@androidx.compose.runtime.Stable
class RowSwipes(
  private val core: T3Core,
  private val shown: ShownThreads,
  private val first: String = "Settle",
  private val second: String = "Snooze",
  private val onMenu: (ThreadRef, ThreadChoices, MenuStep) -> Unit,
) {
  fun action(pull: Float) = if (pull < 0f) first else second

  fun choices(row: ThreadListRow): ThreadChoices? = if (row.onHost && shown.isCurrent(row)) core.choices(row.ref) else null

  suspend fun transcript(ref: ThreadRef, title: String): String {
    val handle = core.thread(ref)
    val rows = try {
      withTimeoutOrNull(5_000) { handle.model.first { it.header.isLoaded } }?.rows ?: handle.model.value.rows
    } finally {
      handle.close()
    }
    return withContext(Dispatchers.Default) {
      buildString {
        append(title)
        for (message in rows) {
          when (message) {
            is UserMessageRow -> append("\n\nUser: ").append(message.text)
            is AssistantMessageRow -> append("\n\nAssistant: ").append(message.text)
            else -> continue
          }
          if (length > 400_000) break
        }
      }
    }
  }

  fun hold(holder: RowHolder) = shown.hold(holder)

  fun release(holder: RowHolder, reset: () -> Unit) = shown.release(holder, reset)

  /** False when the row stays, and then the note says why. */
  fun perform(row: ThreadListRow, command: ThreadCommand, choices: ThreadChoices): Boolean {
    val id = core.perform(row.ref, command, choices) ?: return false
    return core.actions.value.of(id)?.phase !is ActionPhase.Failed
  }

  fun ask(row: ThreadListRow, choices: ThreadChoices, step: MenuStep) = onMenu(row.ref, choices, step)

  /** Waits, for as long as a gap in the list may stand, until the list has [row] somewhere else. */
  suspend fun moved(row: ThreadListRow) {
    withTimeoutOrNull(MOVE_WAIT_MS) { core.threads.first { it.rowOf(row.ref)?.section != row.section } }
  }

  private companion object {
    const val MOVE_WAIT_MS = 400L
  }
}

fun Modifier.swipes(row: ThreadListRow, swipes: RowSwipes): Modifier = this then RowSwipeElement(row, swipes) then RowSlideElement

private data class RowSwipeElement(val row: ThreadListRow, val swipes: RowSwipes) : ModifierNodeElement<RowSwipeNode>() {
  override fun create() = RowSwipeNode(row, swipes)

  override fun update(node: RowSwipeNode) = node.update(row, swipes)

  override fun InspectorInfo.inspectableProperties() {
    name = "swipes"
  }
}

private data object RowSlideElement : ModifierNodeElement<RowSlideNode>() {
  override fun create() = RowSlideNode()

  override fun update(node: RowSlideNode) = Unit

  override fun InspectorInfo.inspectableProperties() {
    name = "slides"
  }
}

/** Slides the row for the [RowSwipeNode] around it, which draws outside the moving layer and so never redraws the row. */
private class RowSlideNode : Modifier.Node(), LayoutModifierNode {
  private var swipe: RowSwipeNode? = null

  override fun onAttach() {
    swipe = findNearestAncestor(RowSwipeNode.Key) as RowSwipeNode?
  }

  override fun onDetach() {
    swipe = null
  }

  override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
    val placeable = measurable.measure(constraints)
    val swipe = swipe ?: return layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    swipe.width = placeable.width
    return layout(placeable.width, (placeable.height * (1f - swipe.closed)).roundToInt()) {
      if (swipe.active) placeable.placeWithLayer(0, 0) { translationX = swipe.offset } else placeable.place(0, 0)
    }
  }
}

/** One row under a finger. Until a drag starts it only listens. A frame of a drag moves the row and draws what is behind it. */
private class RowSwipeNode(private var row: ThreadListRow, private var swipes: RowSwipes) :
  DelegatingNode(), DrawModifierNode, TraversableNode, CompositionLocalConsumerModifierNode, RowHolder {
  override val traverseKey = Key
  var active by mutableStateOf(false)
    private set

  var offset by mutableFloatStateOf(0f)
    private set

  var closed by mutableFloatStateOf(0f)
    private set

  var width = 0
  private var leaving = false
  private var settling: Job? = null
  private var choices: ThreadChoices? = null

  /** Whether letting go now does something. */
  private var armed by mutableStateOf(false)

  init {
    delegate(SuspendingPointerInputModifierNode { awaitEachGesture { drag() } })
  }

  fun update(row: ThreadListRow, swipes: RowSwipes) {
    val other = row.ref != this.row.ref
    if (other || swipes !== this.swipes) letGo()
    this.row = row
    this.swipes = swipes
  }

  override fun onDetach() = letGo()

  override fun letGo() {
    settling?.cancel()
    settling = null
    if (active) finish()
  }

  private fun finish() = swipes.release(this) {
    offset = 0f
    closed = 0f
    armed = false
    leaving = false
    choices = null
    active = false
  }

  private suspend fun AwaitPointerEventScope.drag() {
    val down = awaitFirstDown(requireUnconsumed = false)
    if (leaving) return
    val slop = viewConfiguration.touchSlop
    val tracker = VelocityTracker()
    tracker.addPointerInputChange(down)
    var total = Offset.Zero
    var dragging = false
    var pull = 0f
    try {
      while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.firstOrNull { it.id == down.id } ?: return
        if (leaving || (dragging && !active)) return
        if (!change.pressed) {
          if (dragging && !change.isConsumed) {
            change.consume()
            tracker.addPointerInputChange(change)
            dragging = false
            released(pull, tracker.calculateVelocity().x)
          }
          return
        }
        if (!dragging && change.isConsumed) return
        tracker.addPointerInputChange(change)
        val moved = change.positionChange()
        if (!dragging) {
          total += moved
          if (total.getDistance() <= slop) continue
          if (abs(total.x) <= slop || abs(total.x) <= abs(total.y) * SIDEWAYS) {
            if (abs(total.y) > slop) return
            continue
          }
          if (!start()) return change.consume()
          dragging = true
          pull = offset + total.x - if (total.x > 0f) slop else -slop
        } else {
          pull += moved.x
        }
        change.consume()
        follow(pull)
      }
    } finally {
      if (dragging && active) springBack()
    }
  }

  private fun start(): Boolean {
    val now = (if (active) choices else swipes.choices(row)) ?: return false
    settling?.cancel()
    choices = now
    swipes.hold(this)
    active = true
    return true
  }

  private fun reach(): Float = with(requireDensity()) { maxOf(96.dp.toPx(), width * 0.4f) }

  private fun blocked(pull: Float) = when (swipes.action(pull)) {
    "Settle" -> choices?.leadBlock != null
    "Snooze" -> choices?.snoozeBlock != null
    else -> false
  }

  private fun allows(pull: Float) = when (swipes.action(pull)) {
    "Snooze" -> choices?.snooze == true
    "Mark unread" -> choices?.markUnread == true
    else -> true
  }

  private fun follow(pull: Float) {
    offset = if (!allows(pull) || blocked(pull)) pull * RESISTED else pull
    val arm = allows(pull) && abs(pull) >= reach()
    if (arm == armed) return
    armed = arm
    val feedback =
      when {
        Build.VERSION.SDK_INT < 34 -> HapticFeedbackConstants.CLOCK_TICK
        arm -> HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
        else -> HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
      }
    currentValueOf(LocalView).performHapticFeedback(feedback)
  }

  private fun released(pull: Float, velocity: Float) {
    val flung = velocity * pull > 0f && abs(velocity) > FLINGS * currentValueOf(LocalViewConfiguration).minimumFlingVelocity && abs(pull) > reach() * FLUNG_REACH
    val known = choices
    if (known == null || !allows(pull) || !(armed || flung)) return springBack()
    val action = swipes.action(pull)
    when (action) {
      "Pin" -> swipes.perform(row, known.pin, known)
      "Mark unread" -> swipes.perform(row, ThreadCommand.MarkUnread, known)
      "Copy thread" -> {
        val context = currentValueOf(LocalView).context
        val ref = row.ref
        coroutineScope.launch { copyToClipboard(context, swipes.transcript(ref, known.title), sensitive = true) }
      }
    }
    if (action != "Settle" && action != "Snooze") return springBack()
    val step = if (action == "Snooze") MenuStep.Snooze else if (known.leadStakes.isNotEmpty()) MenuStep.ConfirmLead else null
    if (step != null && !blocked(pull)) {
      springBack()
      return swipes.ask(row, known, step)
    }
    if (swipes.perform(row, if (action == "Snooze") ThreadCommand.Snooze(0) else known.lead, known)) leave(velocity) else springBack()
  }

  private fun springBack() {
    if (!isAttached) return letGo()
    val from = offset
    settling = coroutineScope.launch {
      Animatable(from).animateTo(0f, spring(dampingRatio = 1f, stiffness = 700f)) { offset = value }
      finish()
    }
  }

  private fun leave(velocity: Float) {
    leaving = true
    val from = offset
    val to = if (from > 0f) width.toFloat() else -width.toFloat()
    val speed = maxOf(abs(velocity), with(requireDensity()) { 2400.dp.toPx() })
    val flight = (abs(from - to) / speed * 1000f).roundToInt().coerceIn(120, 260)
    settling = coroutineScope.launch {
      Animatable(from).animateTo(to, tween(flight, easing = LinearOutSlowInEasing)) { offset = value }
      Animatable(0f).animateTo(1f, tween(CLOSE_MS, easing = CLOSE)) { closed = value }
      swipes.moved(row)
      finish()
    }
  }

  override fun ContentDrawScope.draw() {
    if (!active) return drawContent()
    val at = offset
    if (at != 0f) {
      if (closed > 0f) clipRect { this@draw.pill(at) } else pill(at)
    }
    if (closed == 0f) drawContent()
  }

  private fun ContentDrawScope.pill(at: Float) {
    val known = choices?.takeIf { allows(at) } ?: return
    val colors = currentValueOf(LocalFastTheme).colors
    val edge = 4.dp.toPx()
    val gap = 6.dp.toPx()
    val inset = 4.dp.toPx()
    val wide = abs(at) - edge - gap
    val high = size.height - 2 * inset
    if (wide <= 0f || high <= 0f) return
    val left = if (at < 0f) size.width - edge - wide else edge
    val radius = minOf(16.dp.toPx(), wide / 2, high / 2)
    drawRoundRect(if (blocked(at)) colors.groupedCard else fill(known.lead, at, colors), Offset(left, inset), Size(wide, high), CornerRadius(radius))
    val icon = 20.dp.toPx()
    val shown = icon * if (armed) 1f else 0.8f
    if (wide < icon + gap || high < icon) return
    translate(left + (wide - shown) / 2, inset + (high - shown) / 2) {
      val glyph = when (swipes.action(at)) {
        "Pin" -> Glyphs.Pin
        "Mark unread" -> Glyphs.Mail
        "Copy thread" -> Glyphs.Copy
        "Snooze" -> Glyphs.Clock
        else -> leadGlyph(known.lead)
      }
      drawGlyph(glyph, if (blocked(at)) colors.foregroundMuted else colors.screen, shown)
    }
  }

  private fun fill(lead: ThreadCommand, at: Float, colors: FastColors) =
    when {
      swipes.action(at) != "Settle" -> colors.statusIndigo
      lead == ThreadCommand.Settle -> colors.statusDone
      else -> colors.statusSky
    }

  companion object Key {
    private const val SIDEWAYS = 1.15f
    private const val RESISTED = 0.15f
    private const val FLINGS = 4f
    private const val FLUNG_REACH = 0.35f
    private const val CLOSE_MS = 220
    private val CLOSE = CubicBezierEasing(0.2f, 0f, 0f, 1f)
  }
}
