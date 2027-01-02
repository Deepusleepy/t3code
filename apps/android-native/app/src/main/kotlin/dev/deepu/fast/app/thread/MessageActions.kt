package dev.deepu.fast.app.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.images.MessageImages
import dev.deepu.fast.app.sidechat.ForkThreadSheet
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.evidence.TextLines
import dev.deepu.fast.core.markdown.InlineParser
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.sidechat.*
import java.util.UUID
import kotlinx.coroutines.launch

internal fun FastTheme.replyTheme(): FastTheme {
  val reply = with(type) {
    FastType(sans, mono, micro, caption, label, footnote, assistant,
      headline, title, secondaryHeader, section, chatRow, meta, assistant, inboxTitle, inboxAction, inboxMeta,
      codeScale, headingSizes, headingLineHeightScale, eyebrowTracking, regular, medium, semibold, bold)
  }
  return FastTheme(colors, { syntax }, reply, space, radius, size, motion)
}

internal fun List<FeedRow>.replyFold(index: Int): RunFoldRow? {
  val reply = getOrNull(index) as? AssistantMessageRow ?: return null
  if (reply.streaming) return null
  for (i in index - 1 downTo 0) {
    when (val item = this[i]) {
      is UserMessageRow, is DividerRow -> return null
      is RunFoldRow -> return item.takeIf {
        it.kind == FoldKind.Worked && (reply.foldKey == null || reply.foldKey == it.key)
      }
      is AssistantMessageRow -> if (item.foldKey == null) return null
      else -> Unit
    }
  }
  return null
}

@Composable
internal fun ReplyFork(ref: ThreadRef, reply: Pair<ForkPoint.Reply, String>, live: LiveConversation?, close: () -> Unit, open: (ThreadRef) -> Unit) {
  val scope = rememberCoroutineScope()
  val request = remember(reply) { ThreadFork(UUID.randomUUID().toString(), ref, ThreadId(UUID.randomUUID().toString()), reply.first) }
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  ForkThreadSheet(reply.first, reply.second, { if (!busy) close() }, busy, live != null,
    if (failed) "Couldn’t confirm the fork. Try again." else null) {
    if (live != null && !busy) {
      busy = true
      scope.launch {
        failed = !live.send(request.command())
        busy = false
        if (!failed) {
          close()
          open(ThreadRef(ref.environmentId, request.target))
        }
      }
    }
  }
}

@Composable
internal fun MessageActions(
  row: FeedRow,
  fold: RunFoldRow?,
  actions: TranscriptActions,
  showTime: Boolean,
  keepTimes: Boolean,
  toggleTimes: () -> Unit,
  distance: () -> Float,
  showActions: Boolean = false,
  content: @Composable () -> Unit,
) {
  val user = row as? UserMessageRow
  val currentRow by rememberUpdatedState(row)
  val lookup = remember(row.key) { { currentRow } }
  MessageActions(
    rowKey = row.key,
    isUser = user != null,
    time = user?.sentAtEpochMs ?: fold?.endedAtEpochMs,
    fold = fold,
    actions = actions,
    showTime = showTime,
    keepTimes = keepTimes,
    toggleTimes = toggleTimes,
    distance = distance,
    showActions = showActions,
    currentRow = lookup,
    content = content,
  )
}

@Composable
internal fun MessageActions(
  rowKey: String,
  isUser: Boolean,
  time: Long?,
  fold: RunFoldRow?,
  actions: TranscriptActions,
  showTime: Boolean,
  keepTimes: Boolean,
  toggleTimes: () -> Unit,
  distance: () -> Float,
  showActions: Boolean = false,
  currentRow: () -> FeedRow?,
  content: @Composable () -> Unit,
) {
  var open by remember(rowKey) { mutableStateOf(false) }
  var citing by remember(rowKey) { mutableStateOf(false) }
  val haptic = LocalHapticFeedback.current
  Column(Modifier.fillMaxWidth().pointerInput(rowKey) {
    detectTapGestures(onLongPress = {
      haptic.performHapticFeedback(HapticFeedbackType.LongPress)
      open = true
    })
  }.semantics { onLongClick("Message actions") { open = true; true } }) {
    val clock = LocalIs24Hour.current
    val label = if (showTime && time != null && time > 0) remember(time, clock) {
      Format.messageTime(time, System.currentTimeMillis(), clock)
    } else null
    if (!keepTimes && label != null) {
      Box(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().graphicsLayer {
          val shift = distance().coerceIn(0f, 92.dp.toPx())
          translationX = if (!isUser) shift else -minOf(shift, size.width * .16f)
        }) { content() }
        Txt(label, Fast.type.caption, Fast.colors.foregroundMuted,
          Modifier.align(if (!isUser) Alignment.CenterStart else Alignment.CenterEnd)
            .then(if (!isUser) Modifier.widthIn(max = 84.dp) else Modifier.fillMaxWidth(.15f))
            .graphicsLayer { alpha = (distance() / 64.dp.toPx()).coerceIn(0f, 1f) })
      }
    } else {
      content()
    }
    if (keepTimes && label != null) Txt(label, Fast.type.caption, Fast.colors.foregroundMuted,
      Modifier.align(if (!isUser) Alignment.Start else Alignment.End))
    if (showActions) {
      IconButton(Glyphs.Dots, "Message actions", { open = true },
        Modifier.align(if (!isUser) Alignment.Start else Alignment.End).size(40.dp))
    }
    if (open || citing) {
      val row = currentRow()
      val user = row as? UserMessageRow
      val reply = row as? AssistantMessageRow
      val context = LocalContext.current
      val scope = rememberCoroutineScope()
      val text = remember(row) { user?.text ?: reply?.text?.toString().orEmpty() }
      if (citing && reply != null && actions.thread != null && actions.insert != null) {
        val message = remember(reply, actions.thread) { AssistantMessage(actions.thread, reply.messageId, text) }
        CitationSheet(message, actions.insert) { citing = false }
      } else FastMenu(open, { open = false }) {
        if (text.isNotBlank()) {
          FastMenuItem("Copy message") { open = false; copyToClipboard(context, text) }
          FastMenuItem("Select text") { open = false; actions.onRead(Reading("Select text", null, TextLines.of(text), mono = false)) }
          FastMenuItem("Share response") {
            scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
              shareText(context, text)
              open = false
            }
          }
          actions.insert?.let { insert ->
            FastMenuItem("Quote") { open = false; insert(text.prependIndent("> ")) }
            if (user != null) FastMenuItem("Edit in composer") { open = false; insert(text) }
            if (reply != null && !reply.streaming && actions.thread != null) {
              FastMenuItem("Add citation") { open = false; citing = true }
            }
          }
        }
        val retry = (user?.delivery as? Delivery.Pending)?.operation?.takeIf { it.canRetry }
        if (retry != null) FastMenuItem("Retry") { open = false; actions.onRetry(retry) }
        actions.onSide?.let { side -> FastMenuItem("Side chat") { open = false; side() } }
        if (reply != null && !reply.streaming) {
          val point = fold?.runId?.let(ForkPoint::Reply)
          if (point != null && actions.fork != null) FastMenuItem("Fork from reply") {
            open = false
            actions.fork.invoke(point, text.take(512))
          }
          actions.playback(reply, text)
        }
        FastMenuItem(if (keepTimes) "Hide timestamps" else "Keep timestamps visible") { open = false; toggleTimes() }
      }
    }
  }
}

@Composable
private fun CitationSheet(message: AssistantMessage, insert: (String) -> Unit, dismiss: () -> Unit) {
  val text = message.text
  val field = remember(text) { TextFieldState(text) }
  FastSheet(true, dismiss) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Txt("Select a passage to cite", Fast.type.bodyMedium, Fast.colors.foreground)
      BasicTextField(state = field, readOnly = true, textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 240.dp))
      val range = field.selection
      val start = if (range.collapsed) 0 else range.min
      val end = if (range.collapsed) text.length else range.max
      val valid = end - start in 1..8000 && text.substring(start, end).isNotBlank()
      if (!valid) Txt("Choose up to 8,000 characters.", Fast.type.footnote, Fast.colors.foregroundMuted)
      FastButton("Add citation", ButtonTone.Primary, {
        insert(message.cite(start, end).markdown())
        dismiss()
      }, enabled = valid)
    }
  }
}

private const val COLLAPSIBLE_USER_CHARS = 700
private const val COLLAPSED_USER_LINES = 8
private const val MAX_USER_MARKDOWN_CHARS = 8_192
private const val MAX_USER_MARKDOWN_LINES = 128
private const val MAX_USER_MARKDOWN_DEPTH = 8
private const val MAX_USER_LINK_DEPTH = 16
private const val MAX_USER_TABLE_PIPES = 16
private const val MAX_USER_TABLE_CELLS = 512
private val userBlockMarker = Regex(""">|(?:[-+*]|[0-9]{1,9}[.)]|\[[ xX]\])(?= |$)""")

private fun String.canRenderUserMarkdown(): Boolean {
  if (length > MAX_USER_MARKDOWN_CHARS) return false
  var linkDepth = 0
  val mayHaveLiteralBrackets = '\\' in this || '`' in this
  for (char in this) {
    if (char == '[' && ++linkDepth > MAX_USER_LINK_DEPTH) return false
    if (char == ']' && !mayHaveLiteralBrackets && linkDepth > 0) linkDepth--
  }
  var columns = 1
  for ((index, line) in lineSequence().withIndex()) {
    if (index >= MAX_USER_MARKDOWN_LINES) return false
    val pipes = line.count { it == '|' }
    columns = maxOf(columns, pipes + 1)
    if (pipes > MAX_USER_TABLE_PIPES || columns * (index + 1) > MAX_USER_TABLE_CELLS) return false
    var start = 0
    var depth = 0
    while (start < line.length) {
      while (start < line.length && line[start].isWhitespace()) start++
      val marker = userBlockMarker.matchAt(line, start) ?: break
      start = marker.range.last + 1
      if (++depth > MAX_USER_MARKDOWN_DEPTH || start > 2 * MAX_USER_MARKDOWN_DEPTH) return false
    }
  }
  return true
}

private val sentBubbleShape = RoundedCornerShape(18.dp)

@Composable
internal fun SentBubble(row: UserMessageRow, expanded: Boolean, actions: TranscriptActions) {
  val theme = Fast.theme
  val colors = theme.colors
  val markdown = theme.userBubbleMd
  val author = row.author?.let { actions.author(it) }
  Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalAlignment = Alignment.End) {
    if (author != null) Row(
      Modifier.fillMaxWidth().padding(bottom = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Txt(author.text, theme.type.labelMedium, colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 2)
      author.open?.let {
        Box(actions.open(it).heightIn(min = theme.size.touch), contentAlignment = Alignment.Center) {
          Txt("Open thread", theme.type.labelMedium, colors.primaryText, maxLines = 1, softWrap = false)
        }
      }
    }
    Column(Modifier.widthIn(max = theme.size.readableMaxWidth).fillMaxWidth(.84f), horizontalAlignment = Alignment.End) {
      Column(Modifier.background(colors.userBubble, sentBubbleShape)
        .padding(horizontal = 15.dp, vertical = 10.dp)) {
        val collapsible = row.text.length > COLLAPSIBLE_USER_CHARS
        if (collapsible && !expanded) {
          val preview = remember(row.text, markdown) {
            val text = row.text.take(COLLAPSIBLE_USER_CHARS)
            if (text.canRenderUserMarkdown()) InlineParser.parse(text).toAnnotated(markdown) else AnnotatedString(text)
          }
          BasicText(preview, style = theme.type.body, color = { colors.userBubbleForeground }, maxLines = COLLAPSED_USER_LINES, overflow = TextOverflow.Ellipsis)
        } else if (row.text.isNotBlank()) {
          val blocks = remember(row.text) { row.text.takeIf { it.canRenderUserMarkdown() }?.let(MarkdownParser::parse) }
          if (blocks == null) Txt(row.text, theme.type.body, colors.userBubbleForeground)
          else MarkdownBlocks(blocks, markdown)
        }
        if (row.attachments.isNotEmpty()) MessageImages(row.messageId.value, row.attachments, Modifier.padding(top = 4.dp))
        if (collapsible) Pressable({ actions.onToggle(row.key) }, Modifier.align(Alignment.End).heightIn(min = theme.size.touch)) {
          Txt(if (expanded) "Show less" else "Show full message", theme.type.labelMedium, colors.userBubbleForegroundMuted)
        }
      }
    }
  }
}
