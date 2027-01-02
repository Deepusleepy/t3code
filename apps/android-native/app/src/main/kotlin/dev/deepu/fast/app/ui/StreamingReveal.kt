package dev.deepu.fast.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.files.LocalFileLinks
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.MdPalette
import dev.deepu.fast.core.markdown.CodeSpan
import dev.deepu.fast.core.markdown.InlineSpan
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.MdInline
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.ReplyPiece
import dev.deepu.fast.core.present.StreamingPacer
import kotlinx.coroutines.delay

private const val WORD_FADE_NANOS = 200_000_000L
private const val BLOCK_FADE_NANOS = 200_000_000L
private const val STALL_INDICATOR_MS = 600L
private const val MAX_SHOWN_BLOCKS = 512

@Stable
internal class StreamingRevealTracker {
  private val shownBlocks = HashSet<String>()
  private val revealedLengths = HashMap<String, Int>()
  private val initialBlockCounts = HashMap<String, Int>()
  private val initialTextLengths = HashMap<String, Int>()
  private val draining = mutableStateMapOf<String, Boolean>()
  private var seeded = false

  fun seedInitialRows(rows: List<FeedRow>) {
    if (seeded || rows.isEmpty()) return
    seeded = true
    for (i in rows.indices) {
      val row = rows[i] as? AssistantMessageRow ?: continue
      if (!row.streaming) continue
      val count = row.blocks?.size ?: 0
      initialBlockCounts[row.key] = count
      initialTextLengths[row.key] = row.text.length
      for (b in 0 until count) {
        shownBlocks.add(blockKey(row.key, b))
      }
    }
  }

  fun initialLengthFor(rowKey: String, blockIndex: Int, currentLength: Int): Int {
    val key = blockKey(rowKey, blockIndex)
    val saved = revealedLengths[key]
    val seededLen = if (blockIndex < 0) {
      initialTextLengths[rowKey] ?: 0
    } else {
      val count = initialBlockCounts[rowKey]
      if (count != null && blockIndex < count) currentLength else 0
    }
    return maxOf(saved ?: 0, seededLen).coerceAtMost(currentLength)
  }

  fun recordRevealed(key: String, length: Int) {
    if (revealedLengths.size >= MAX_SHOWN_BLOCKS && !revealedLengths.containsKey(key)) revealedLengths.clear()
    revealedLengths[key] = length
  }

  fun isBlockShown(key: String): Boolean = key in shownBlocks

  fun markBlockShown(key: String) {
    if (shownBlocks.size >= MAX_SHOWN_BLOCKS) shownBlocks.clear()
    shownBlocks.add(key)
  }

  fun setDraining(key: String, active: Boolean) {
    if (active) draining[key] = true else draining.remove(key)
  }

  fun isDraining(key: String): Boolean = draining.containsKey(key)

  companion object {
    fun blockKey(rowKey: String, blockIndex: Int): String = "$rowKey:$blockIndex"
  }
}

@Stable
internal class StreamingFadeState {
  private val starts = IntArray(CAPACITY)
  private val ends = IntArray(CAPACITY)
  private val times = LongArray(CAPACITY)
  private var head = 0
  private var count = 0

  var layout: TextLayoutResult? = null
  var active by mutableStateOf(false)
    private set
  val frameNanos = mutableLongStateOf(0L)

  fun noteRange(start: Int, end: Int, nowNanos: Long) {
    if (end <= start) return
    prune(nowNanos)
    if (count == CAPACITY) {
      head = (head + 1) % CAPACITY
      count--
    }
    val idx = (head + count) % CAPACITY
    starts[idx] = start
    ends[idx] = end
    times[idx] = nowNanos
    count++
    frameNanos.longValue = nowNanos
    active = true
  }

  fun tick(nowNanos: Long): Boolean {
    frameNanos.longValue = nowNanos
    prune(nowNanos)
    if (count == 0) {
      active = false
      return false
    }
    return true
  }

  fun clear() {
    head = 0
    count = 0
    active = false
  }

  private fun prune(nowNanos: Long) {
    while (count > 0) {
      val age = nowNanos - times[head]
      if (age < WORD_FADE_NANOS) break
      head = (head + 1) % CAPACITY
      count--
    }
  }

  fun drawMasks(scope: ContentDrawScope, textLayout: TextLayoutResult, nowNanos: Long) {
    val textLen = textLayout.layoutInput.text.length
    if (textLen == 0 || count == 0) return
    for (i in 0 until count) {
      val idx = (head + i) % CAPACITY
      val age = nowNanos - times[idx]
      if (age >= WORD_FADE_NANOS) continue
      val t = (age.toFloat() / WORD_FADE_NANOS).coerceIn(0f, 1f)
      val inv = 1f - t
      val alpha = 1f - inv * inv * inv
      val start = starts[idx].coerceIn(0, textLen - 1)
      val end = ends[idx].coerceIn(start + 1, textLen)
      val firstLine = textLayout.getLineForOffset(start)
      val lastLine = textLayout.getLineForOffset(end - 1)
      for (line in firstLine..lastLine) {
        val top = textLayout.getLineTop(line)
        val bottom = textLayout.getLineBottom(line)
        if (bottom <= top) continue
        val lineEnd = textLayout.getLineEnd(line, visibleEnd = true)
        val rawLeft =
          if (line == firstLine) textLayout.getHorizontalPosition(start, usePrimaryDirection = true)
          else textLayout.getLineLeft(line)
        val rawRight =
          if (line == lastLine) {
            if (end >= lineEnd) textLayout.getLineRight(line)
            else textLayout.getHorizontalPosition(end, usePrimaryDirection = true)
          } else {
            textLayout.getLineRight(line)
          }
        val left = minOf(rawLeft, rawRight)
        val right = maxOf(rawLeft, rawRight)
        if (right > left) {
          scope.drawRect(
            color = Color.Black.copy(alpha = alpha),
            topLeft = Offset(left, top),
            size = Size(right - left, bottom - top),
            blendMode = BlendMode.DstIn,
          )
        }
      }
    }
  }

  private companion object {
    const val CAPACITY = 64
  }
}

private fun Modifier.streamingWordFade(fade: StreamingFadeState): Modifier =
  if (!fade.active) this
  else
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
      .drawWithContent {
        drawContent()
        val textLayout = fade.layout ?: return@drawWithContent
        fade.drawMasks(this, textLayout, fade.frameNanos.longValue)
      }

@Composable
internal fun rememberSmoothStreamingEnabled(): Boolean {
  val view = LocalView.current
  val window = LocalWindowInfo.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val motion by remember(view) { observeMotionEnabled(view) }.collectAsStateWithLifecycle(remember(view) { isMotionEnabledNow(view) })
  var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
  DisposableEffect(lifecycle) {
    val observer = LifecycleEventObserver { _, _ ->
      resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    }
    lifecycle.addObserver(observer)
    onDispose { lifecycle.removeObserver(observer) }
  }
  return motion && resumed && window.isWindowFocused
}

private fun MdInline.slicePrefix(limit: Int): MdInline {
  if (limit >= text.length) return this
  if (limit <= 0) return MdInline("", emptyList())
  val cut = text.substring(0, limit)
  if (spans.isEmpty()) return MdInline(cut, emptyList())
  val clipped = ArrayList<InlineSpan>(spans.size)
  for (i in spans.indices) {
    val span = spans[i]
    if (span.start >= limit) continue
    val end = minOf(span.end, limit)
    if (end > span.start) clipped.add(InlineSpan(span.start, end, span.style, span.url))
  }
  return MdInline(cut, clipped)
}

private fun MdCode.slicePrefix(limit: Int): MdCode {
  if (limit >= code.length) return this
  if (limit <= 0) return MdCode(language, "", emptyList())
  val cut = code.substring(0, limit)
  if (highlights.isEmpty()) return MdCode(language, cut, emptyList())
  val clipped = ArrayList<CodeSpan>(highlights.size)
  for (i in highlights.indices) {
    val span = highlights[i]
    if (span.start >= limit) break
    val end = minOf(span.end, limit)
    if (end > span.start) clipped.add(CodeSpan(span.start, end, span.token))
  }
  return MdCode(language, cut, clipped)
}

@Composable
internal fun StreamingBlockView(
  rowKey: String,
  block: MdBlock,
  piece: ReplyPiece,
  part: MdBlock,
  cut: CutBlock?,
  unfinishedLine: Boolean,
  last: Boolean,
  streaming: Boolean,
  tracker: StreamingRevealTracker,
) {
  val blockKey = StreamingRevealTracker.blockKey(rowKey, piece.block)
  val smooth = rememberSmoothStreamingEnabled()
  val isPacedTail = last && (part is MdParagraph || part is MdHeading || part is MdCode)
  if (!isPacedTail) {
    StreamingFadeInBox(blockKey, streaming, smooth, tracker) {
      MarkdownPiece(block, Fast.theme.assistantMd, cut, unfinishedLine, piece.takeUnless { it.kind == dev.deepu.fast.core.present.PieceKind.Block }, part)
    }
    return
  }

  val fullText =
    when (part) {
      is MdParagraph -> part.text.text
      is MdHeading -> part.text.text
      is MdCode -> part.code
      else -> ""
    }
  val initialLen = remember(blockKey) {
    tracker.markBlockShown(blockKey)
    tracker.initialLengthFor(rowKey, piece.block, fullText.length)
  }
  val pacer = remember(blockKey) { StreamingPacer().apply { reset(initialLen) } }
  val fade = remember(blockKey) { StreamingFadeState() }
  var revealed by remember(blockKey) { mutableIntStateOf(initialLen) }
  var stalled by remember(blockKey) { mutableStateOf(false) }

  DisposableEffect(blockKey) {
    tracker.markBlockShown(blockKey)
    onDispose {
      tracker.recordRevealed(blockKey, revealed)
      tracker.setDraining(blockKey, false)
      fade.clear()
    }
  }

  LaunchedEffect(pacer, fullText, streaming, smooth) {
    if (!smooth) {
      pacer.update(fullText, streaming, smooth = false, nowSec = 0.0)
      revealed = fullText.length
      tracker.recordRevealed(blockKey, revealed)
      fade.clear()
      tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    val startNanos = withFrameNanos { it }
    val startSec = startNanos / 1_000_000_000.0
    val prevBeforeUpdate = revealed
    pacer.update(fullText, streaming, smooth = true, nowSec = startSec)
    val nowRevealed = pacer.revealedLength(startSec)
    if (nowRevealed != prevBeforeUpdate) {
      if (nowRevealed > prevBeforeUpdate && part !is MdCode) fade.noteRange(prevBeforeUpdate, nowRevealed, startNanos)
      revealed = nowRevealed
      tracker.recordRevealed(blockKey, nowRevealed)
    }
    tracker.setDraining(blockKey, pacer.isWaiting(startSec) || revealed < fullText.length || fade.active)
    var lastStepNanos = startNanos
    while (pacer.isWaiting(lastStepNanos / 1_000_000_000.0)) {
      val frameNanos = withFrameNanos { it }
      if (frameNanos - lastStepNanos < StreamingPacer.REVEAL_INTERVAL_MS * 1_000_000L) continue
      lastStepNanos = frameNanos
      val nowSec = frameNanos / 1_000_000_000.0
      val prev = revealed
      if (pacer.step(nowSec)) {
        val next = pacer.currentRevealed
        if (next > prev && part !is MdCode) fade.noteRange(prev, next, frameNanos)
        revealed = next
        tracker.recordRevealed(blockKey, next)
      }
    }
    val endLen = pacer.currentRevealed
    if (endLen != revealed) {
      revealed = endLen
      tracker.recordRevealed(blockKey, endLen)
    }
    tracker.setDraining(blockKey, !streaming && fade.active)
    tracker.markBlockShown(blockKey)
  }

  LaunchedEffect(fade, fade.active, smooth, streaming) {
    if (!fade.active) {
      if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    if (!smooth) {
      fade.clear()
      if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    while (fade.active) {
      val now = withFrameNanos { it }
      if (!fade.tick(now)) break
    }
    if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
  }

  val caughtUp = revealed >= fullText.length
  LaunchedEffect(blockKey, streaming, fullText.length, caughtUp, smooth) {
    stalled = false
    if (!streaming || !caughtUp) return@LaunchedEffect
    delay(STALL_INDICATOR_MS)
    if (revealed >= fullText.length) stalled = true
  }

  val theme = Fast.theme
  val palette = theme.assistantMd
  val shownLen = revealed.coerceIn(0, fullText.length)

  Column(Modifier.fillMaxWidth()) {
    when {
      part is MdParagraph && (streaming || shownLen < fullText.length || fade.active) -> {
        val sliced = remember(part.text, shownLen) { part.text.slicePrefix(shownLen) }
        StreamingInlineText(sliced, palette, theme.type.body, palette.body, fade)
      }
      part is MdHeading && (streaming || shownLen < fullText.length || fade.active) -> {
        val style = theme.type.headings[(part.level - 1).coerceIn(0, theme.type.headings.lastIndex)]
        val sliced = remember(part.text, shownLen) { part.text.slicePrefix(shownLen) }
        StreamingInlineText(sliced, palette, style, palette.strong, fade)
      }
      part is MdCode && (streaming || shownLen < fullText.length) -> {
        val sliced = remember(part, shownLen) { part.slicePrefix(shownLen) }
        StreamingFadeInBox(blockKey, streaming, smooth, tracker) {
          MarkdownPiece(sliced, palette, cut, unfinishedLine, piece.takeUnless { it.kind == dev.deepu.fast.core.present.PieceKind.Block }, sliced)
        }
      }
      else -> {
        MarkdownPiece(block, palette, cut, unfinishedLine, piece.takeUnless { it.kind == dev.deepu.fast.core.present.PieceKind.Block }, part)
      }
    }
    if (stalled && streaming && shownLen >= fullText.length) {
      SteppedShimmer("Thinking", theme.type.footnote, Modifier.padding(top = theme.space.unit * 1.5f))
    }
  }
}

@Composable
internal fun StreamingPlainText(
  rowKey: String,
  fullText: String,
  streaming: Boolean,
  tracker: StreamingRevealTracker,
) {
  val blockKey = StreamingRevealTracker.blockKey(rowKey, -1)
  val smooth = rememberSmoothStreamingEnabled()
  val initialLen = remember(blockKey) { tracker.initialLengthFor(rowKey, -1, fullText.length) }
  val pacer = remember(blockKey) { StreamingPacer().apply { reset(initialLen) } }
  val fade = remember(blockKey) { StreamingFadeState() }
  var revealed by remember(blockKey) { mutableIntStateOf(initialLen) }
  var stalled by remember(blockKey) { mutableStateOf(false) }

  DisposableEffect(blockKey) {
    tracker.markBlockShown(blockKey)
    onDispose {
      tracker.recordRevealed(blockKey, revealed)
      tracker.setDraining(blockKey, false)
      fade.clear()
    }
  }

  LaunchedEffect(pacer, fullText, streaming, smooth) {
    if (!smooth) {
      pacer.update(fullText, streaming, smooth = false, nowSec = 0.0)
      revealed = fullText.length
      tracker.recordRevealed(blockKey, revealed)
      fade.clear()
      tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    val startNanos = withFrameNanos { it }
    val startSec = startNanos / 1_000_000_000.0
    val prevBeforeUpdate = revealed
    pacer.update(fullText, streaming, smooth = true, nowSec = startSec)
    val nowRevealed = pacer.revealedLength(startSec)
    if (nowRevealed != prevBeforeUpdate) {
      if (nowRevealed > prevBeforeUpdate) fade.noteRange(prevBeforeUpdate, nowRevealed, startNanos)
      revealed = nowRevealed
      tracker.recordRevealed(blockKey, nowRevealed)
    }
    tracker.setDraining(blockKey, pacer.isWaiting(startSec) || revealed < fullText.length || fade.active)
    var lastStepNanos = startNanos
    while (pacer.isWaiting(lastStepNanos / 1_000_000_000.0)) {
      val frameNanos = withFrameNanos { it }
      if (frameNanos - lastStepNanos < StreamingPacer.REVEAL_INTERVAL_MS * 1_000_000L) continue
      lastStepNanos = frameNanos
      val nowSec = frameNanos / 1_000_000_000.0
      val prev = revealed
      if (pacer.step(nowSec)) {
        val next = pacer.currentRevealed
        if (next > prev) fade.noteRange(prev, next, frameNanos)
        revealed = next
        tracker.recordRevealed(blockKey, next)
      }
    }
    val endLen = pacer.currentRevealed
    if (endLen != revealed) {
      revealed = endLen
      tracker.recordRevealed(blockKey, endLen)
    }
    tracker.setDraining(blockKey, !streaming && fade.active)
    tracker.markBlockShown(blockKey)
  }

  LaunchedEffect(fade, fade.active, smooth, streaming) {
    if (!fade.active) {
      if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    if (!smooth) {
      fade.clear()
      if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
      return@LaunchedEffect
    }
    while (fade.active) {
      val now = withFrameNanos { it }
      if (!fade.tick(now)) break
    }
    if (!streaming && revealed >= fullText.length) tracker.setDraining(blockKey, false)
  }

  val caughtUp = revealed >= fullText.length
  LaunchedEffect(blockKey, streaming, fullText.length, caughtUp, smooth) {
    stalled = false
    if (!streaming || !caughtUp) return@LaunchedEffect
    delay(STALL_INDICATOR_MS)
    if (revealed >= fullText.length) stalled = true
  }

  val theme = Fast.theme
  val shownLen = revealed.coerceIn(0, fullText.length)
  val shown = if (shownLen >= fullText.length) fullText else fullText.substring(0, shownLen)

  Column(Modifier.fillMaxWidth()) {
    BasicText(
      shown,
      modifier = Modifier.streamingWordFade(fade),
      style = theme.type.body,
      color = { theme.colors.foreground },
      onTextLayout = { fade.layout = it },
    )
    if (stalled && streaming && shownLen >= fullText.length) {
      SteppedShimmer("Thinking", theme.type.footnote, Modifier.padding(top = theme.space.unit * 1.5f))
    }
  }
}

@Composable
private fun StreamingInlineText(
  inline: MdInline,
  palette: MdPalette,
  style: TextStyle,
  color: Color,
  fade: StreamingFadeState,
) {
  val modifier = Modifier.streamingWordFade(fade)
  if (inline.spans.isEmpty()) {
    BasicText(inline.text, modifier, style = style, color = { color }, onTextLayout = { fade.layout = it })
    return
  }
  val opensFiles = LocalFileLinks.current != null
  val annotated = remember(inline, palette, opensFiles) { inline.toAnnotated(palette, opensFiles) }
  BasicText(annotated, modifier, style = style, color = { color }, onTextLayout = { fade.layout = it })
}

@Composable
private fun StreamingFadeInBox(
  blockKey: String,
  streaming: Boolean,
  smooth: Boolean,
  tracker: StreamingRevealTracker,
  content: @Composable () -> Unit,
) {
  val shouldFade = remember(blockKey) { streaming && smooth && !tracker.isBlockShown(blockKey) }
  if (!shouldFade) {
    content()
    return
  }
  val alphaState = remember(blockKey) { mutableFloatStateOf(0f) }
  var animating by remember(blockKey) { mutableStateOf(true) }
  LaunchedEffect(blockKey, smooth) {
    if (!smooth) {
      alphaState.floatValue = 1f
      animating = false
      tracker.markBlockShown(blockKey)
      return@LaunchedEffect
    }
    val startNanos = withFrameNanos { it }
    while (true) {
      val now = withFrameNanos { it }
      val t = ((now - startNanos).toFloat() / BLOCK_FADE_NANOS).coerceIn(0f, 1f)
      val inv = 1f - t
      alphaState.floatValue = 1f - inv * inv * inv
      if (t >= 1f) break
    }
    animating = false
    tracker.markBlockShown(blockKey)
  }
  Box(if (animating) Modifier.graphicsLayer { alpha = alphaState.floatValue } else Modifier) {
    content()
  }
}
