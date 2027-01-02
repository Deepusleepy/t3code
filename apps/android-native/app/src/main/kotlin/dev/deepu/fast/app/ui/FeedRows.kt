package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.admin.McpSignInAction
import dev.deepu.fast.app.images.LocalImageHost
import dev.deepu.fast.app.images.MessageImages
import dev.deepu.fast.app.peers.PeerRequestAction
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.thread.Reading
import dev.deepu.fast.app.thread.TranscriptActions
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.admin.mcpSignInHost
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.peers.peerLinksStore
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.evidence.EvidenceState
import dev.deepu.fast.core.evidence.TextLines
import dev.deepu.fast.core.markdown.InlineParser
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdTable
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.DividerKind
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.PieceKind
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.ReplyPiece
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.SubagentStatus
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.present.WorkKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

val LocalIs24Hour = compositionLocalOf { false }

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

@Composable
fun UserBubble(
  row: UserMessageRow,
  author: AuthorLine?,
  groupedWithNext: Boolean,
  expanded: Boolean,
  onToggle: (String) -> Unit,
  onRetry: (OperationModel) -> Unit,
  onDiscard: (OperationModel) -> Unit,
  open: (ThreadRef) -> Modifier,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val space = theme.space
  val type = theme.type
  val collapsible = row.text.length > COLLAPSIBLE_USER_CHARS
  Box(Modifier.fillMaxWidth().padding(bottom = if (groupedWithNext) space.userRowGapGrouped else space.userRowGap), contentAlignment = Alignment.TopEnd) {
    Column(Modifier.fillMaxWidth(theme.size.userBubbleMaxFraction), horizontalAlignment = Alignment.End) {
      if (author != null) {
        Row(
          Modifier.padding(bottom = space.unit, end = space.unit / 2),
          horizontalArrangement = Arrangement.spacedBy(space.unit * 3),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Txt(author.text, type.labelMedium, colors.foregroundMuted, Modifier.weight(1f, fill = false), maxLines = 1)
          val ref = author.open
          if (ref != null) Txt("Open thread", type.labelMedium, colors.primaryText, open(ref), maxLines = 1)
        }
      }
      Column(
        Modifier
          .background(colors.userBubble, theme.radius.bubbleShape)
          .padding(horizontal = space.userBubblePadH, vertical = space.userBubblePadV)
      ) {
        if (row.text.isNotBlank()) {
          if (collapsible && !expanded) {
            val preview = remember(row.text, theme.assistantMd) {
              val text = row.text.take(COLLAPSIBLE_USER_CHARS)
              if (text.canRenderUserMarkdown()) InlineParser.parse(text).toAnnotated(theme.assistantMd) else AnnotatedString(text)
            }
            BasicText(preview, style = type.body, color = { colors.userBubbleForeground }, maxLines = COLLAPSED_USER_LINES, overflow = TextOverflow.Ellipsis)
          } else {
            val blocks = remember(row.text) { row.text.takeIf { it.canRenderUserMarkdown() }?.let(MarkdownParser::parse) }
            if (blocks == null) {
              BasicText(row.text, style = type.body, color = { colors.userBubbleForeground })
            } else {
              MarkdownBlocks(blocks, theme.userBubbleMd)
            }
          }
        }
        if (row.attachments.isNotEmpty()) MessageImages(row.messageId.value, row.attachments, Modifier.padding(top = if (row.text.isBlank()) 0.dp else space.unit * 2))
        if (collapsible) {
          Txt(
            if (expanded) "Show less" else "Show full message",
            type.labelMedium,
            colors.userBubbleForegroundMuted,
            Modifier.align(Alignment.End).padding(top = space.unit * 1.5f).tap { onToggle(row.key) },
          )
        }
      }
      val delivery = row.delivery
      Row(
        Modifier.padding(top = space.unit, end = space.unit / 2),
        horizontalArrangement = Arrangement.spacedBy(space.unit * 3),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        when (delivery) {
          Delivery.Sent, is Delivery.UnreadSteer -> {
            if (delivery is Delivery.UnreadSteer && !delivery.continuesLabel) Txt("Unread", type.labelMedium, colors.primaryText, maxLines = 1)
          }
          Delivery.Failed -> Txt("Failed", type.labelMedium, colors.dangerForeground, maxLines = 1)
          is Delivery.Pending -> PendingLine(delivery, row.text, onRetry, onDiscard)
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun RowScope.PendingLine(pending: Delivery.Pending, text: String, onRetry: (OperationModel) -> Unit, onDiscard: (OperationModel) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val operation = pending.operation
  val failed = operation.canRetry && operation.phase != OperationPhase.Sending
  val context = LocalContext.current
  val target = Words.target(pending.mode, pending.targetLabel)
  Txt(
    if (target != null) "$target · ${Words.phase(operation)}" else Words.phase(operation),
    type.labelMedium,
    if (failed) colors.dangerForeground else colors.foregroundMuted,
    Modifier.weight(1f, fill = false),
    maxLines = 2,
  )
  if (operation.canRetry) Txt("Retry", type.labelMedium, colors.primaryText, Modifier.tap { onRetry(operation) }, maxLines = 1)
  if (!operation.canRetry && operation.canDiscard) Txt("Copy", type.labelMedium, colors.primaryText, Modifier.tap { copyToClipboard(context, text) }, maxLines = 1)
  if (operation.canDiscard) Txt(Words.forget(operation), type.labelMedium, colors.foregroundMuted, Modifier.tap { onDiscard(operation) }, maxLines = 1)
}

internal fun TextChunks.hasUnfinishedTableRow(): Boolean {
  for (part in chunks.size downTo 0) {
    val text = if (part == chunks.size) tail else chunks[part]
    for (index in text.indices.reversed()) {
      if (text[index] == '\n') return false
      if (text[index] != '>' && !text[index].isWhitespace()) return true
    }
  }
  return false
}

@Composable
fun AssistantMessage(row: AssistantMessageRow, final: Boolean, actions: TranscriptActions) {
  AssistantMessage(row, final, actions, revealTracker = null)
}

@Composable
internal fun AssistantMessage(row: AssistantMessageRow, final: Boolean, actions: TranscriptActions, revealTracker: StreamingRevealTracker?) {
  val theme = Fast.theme
  val finished = final && !row.streaming
  Column(
    Modifier
      .fillMaxWidth()
      .padding(bottom = if (finished) theme.space.assistantGapFinal else 8.dp)
  ) {
    val blocks = row.blocks
    val plainKey = if (revealTracker != null) StreamingRevealTracker.blockKey(row.key, -1) else ""
    if (blocks != null) MarkdownBlocks(blocks, theme.assistantMd, unfinishedLine = row.streaming && row.text.hasUnfinishedTableRow())
    else if (revealTracker != null && (row.streaming || revealTracker.isDraining(plainKey))) {
      StreamingPlainText(row.key, remember(row) { row.text.toString() }, row.streaming, revealTracker)
    } else Txt(remember(row) { row.text.toString() }, theme.type.body, theme.colors.foreground)
    if (finished) ReplyActions(row, actions)
  }
}

@Composable
@NonRestartableComposable
internal fun AssistantBlockPiece(
  block: MdBlock,
  piece: ReplyPiece,
  part: MdBlock,
  first: Boolean,
  last: Boolean,
  cut: CutBlock?,
  unfinishedLine: Boolean,
  rowKey: String = "",
  streaming: Boolean = false,
  revealTracker: StreamingRevealTracker? = null,
) {
  val theme = Fast.theme
  val split = piece.takeUnless { it.kind == PieceKind.Block }
  Column(
    Modifier
      .fillMaxWidth()
      .padding(
        top = if (first) 0.dp else if (piece.part == 0) theme.space.blockGap else if (piece.kind == PieceKind.List) theme.space.unit else 0.dp,
        bottom = if (!last) 0.dp else 8.dp,
      )
  ) {
    val blockKey = if (revealTracker != null) StreamingRevealTracker.blockKey(rowKey, piece.block) else ""
    if (revealTracker != null && (streaming || revealTracker.isDraining(blockKey))) {
      StreamingBlockView(rowKey, block, piece, part, cut, unfinishedLine, last, streaming, revealTracker)
    } else {
      MarkdownPiece(block, theme.assistantMd, cut, unfinishedLine, split, part)
    }
  }
}

@Composable
fun AssistantPiece(row: AssistantMessageRow, piece: ReplyPiece, first: Boolean, last: Boolean, final: Boolean, cutOf: (block: Int) -> CutBlock, actions: TranscriptActions) {
  val theme = Fast.theme
  val finished = last && final && !row.streaming
  Column(
    Modifier
      .fillMaxWidth()
      .padding(
        top = if (first) 0.dp else if (piece.part == 0) theme.space.blockGap else if (piece.kind == PieceKind.List) theme.space.unit else 0.dp,
        bottom = if (!last) 0.dp else if (finished) theme.space.assistantGapFinal else 8.dp,
      )
  ) {
    val blocks = row.blocks
    if (blocks == null || piece.kind == PieceKind.Text) {
      Txt(remember(row.text, piece) { row.text.slice(piece.from, piece.to).removeSuffix("\n") }, theme.type.body, theme.colors.foreground)
    } else {
      val block = blocks[piece.block]
      val cut = if (block is MdCode || block is MdTable) cutOf(piece.block) else null
      val split = piece.takeUnless { it.kind == PieceKind.Block }
      val part = if (split == null) block else remember(block, split) { split.slice(blocks) }
      MarkdownPiece(block, theme.assistantMd, cut, last && row.streaming && row.text.hasUnfinishedTableRow(), split, part)
    }
    if (finished) ReplyActions(row, actions)
  }
}

@Composable
private fun ReplyActions(row: AssistantMessageRow, actions: TranscriptActions) {
  if (row.text.isEmpty) return
  val theme = Fast.theme
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  Row(Modifier.padding(top = theme.space.unit), horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    SmallIcon(Glyphs.Copy, "Copy message") { copyToClipboard(context, row.text.toString()) }
    SmallIcon(Glyphs.Share, "Share response") { scope.launch(Dispatchers.Main.immediate) { shareText(context, row.text.toString()) } }
    SmallIcon(Glyphs.SelectText, "Select text") { actions.onRead(Reading("Select text", null, TextLines.of(row.text.toString()), mono = false)) }
  }
}

@Composable
@NonRestartableComposable
private fun SmallIcon(glyph: Glyph, label: String, onClick: () -> Unit) {
  val theme = Fast.theme
  IconButton(glyph, label, onClick, Modifier.height(theme.size.codeHeaderHeight), theme.colors.iconMuted, iconSize = if (glyph == Glyphs.Copy) 20.dp else theme.size.iconSmall)
}

@Composable
fun RunFold(row: RunFoldRow, expanded: Boolean, onToggle: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val style = type.footnoteMedium
  val isWorking = row.kind == FoldKind.Working
  val collapsible = !isWorking || row.agentCount > 0
  val label =
    if (isWorking) {
      val start = row.startedAtEpochMs
      if (start != null) "Working for ${Format.elapsed(start, LocalTicker.current.now.value)}" else "Working"
    } else {
      Words.runFold(row)
    }
  Row(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit)
      .heightIn(min = theme.size.foldRowMinHeight)
      .drawBehind {
        val line = theme.size.hairline.toPx()
        drawRect(colors.borderSubtle, Offset(0f, size.height - line), Size(size.width, line))
      }
      .then(if (collapsible) Modifier.tap { onToggle(row.key) } else Modifier)
      .padding(horizontal = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    Txt(label, style, colors.foregroundMuted, maxLines = 1)
    if (collapsible) Icon(if (expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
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

internal val DocumentGlyph = Glyph("M5 4a2 2 0 0 1 2 -2h7l5 5v13a2 2 0 0 1 -2 2H7a2 2 0 0 1 -2 -2Z M14 2v6h5 M9 12h6 M9 16h5")

fun WorkKind.glyph(): Glyph =
  when (this) {
    WorkKind.Command -> Glyphs.Terminal
    WorkKind.Edit -> DocumentGlyph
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
@NonRestartableComposable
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
  val labelStyle = if (failed) type.footnoteMedium else type.footnote
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = if (onClick == null) theme.size.workRowMinHeight else theme.size.touch)
      .clip(theme.radius.fieldShape)
      .then(if (onClick != null) Modifier.tap(onClick = onClick) else Modifier)
      .then(if (chevron == null) Modifier else Modifier.semantics { stateDescription = if (chevron) "Expanded" else "Collapsed" })
      .padding(horizontal = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 1.5f),
  ) {
    Box(Modifier.size(theme.size.workIconSlot), contentAlignment = Alignment.Center) {
      Icon(glyph, if (failed) colors.statusRose else colors.iconMuted, theme.size.iconCode)
    }
    Box(Modifier.weight(1f)) {
      if (live) SteppedShimmer(label, labelStyle)
      else Txt(label, labelStyle, if (failed) colors.statusRose else colors.foreground, maxLines = if (chevron == true) 3 else 1)
    }
    if (failed) Icon(Glyphs.Close, colors.failedIcon, theme.size.iconTiny)
    if (glyph == DocumentGlyph) TranscriptOverflow("Changed file actions", label, "changes.txt")
    if (chevron != null) Icon(if (chevron) Glyphs.ChevronDown else Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
  }
}

@Composable
fun WorkGroup(row: WorkGroupRow, expanded: Set<String>, actions: TranscriptActions) {
  val theme = Fast.theme
  GroupedCard(Modifier.padding(bottom = theme.space.unit * 2)) {
    if (row.entries.size == 1) {
      WorkEntryView(row.entries[0], expanded, actions)
    } else {
      val open = row.key in expanded
      WorkLine(
        glyph = row.entries.firstOrNull()?.kind?.glyph() ?: Glyphs.Tool,
        label = remember(row.summary) { Words.say(row.summary) },
        live = row.live,
        failed = row.failed,
        chevron = open,
        onClick = { actions.onToggle(row.key) },
      )
      if (open) {
        GroupedDivider()
        Column(
          Modifier.padding(start = theme.space.unit * 3).heightIn(max = theme.size.workGroupMaxHeight).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(theme.size.hairline),
        ) {
          for (entry in row.entries) key(entry.itemId.value) { WorkEntryView(entry, expanded, actions) }
        }
      }
    }
  }
}

@Composable
private fun WorkEntryView(entry: WorkEntry, expanded: Set<String>, actions: TranscriptActions) {
  val theme = Fast.theme
  val key = "entry:" + entry.itemId.value
  val detail = entry.detail
  val evidence = entry.evidence
  val opens = detail != null || evidence != null
  val open = opens && key in expanded
  val label = remember(entry.label) { Words.say(entry.label) }
  WorkLine(
    glyph = entry.kind.glyph(),
    label = label,
    live = entry.live,
    failed = entry.failed,
    chevron = if (opens) open else null,
    onClick = if (opens) ({ actions.onToggle(key) }) else null,
  )
  if (!open) return
  val type = theme.type
  Column(
    Modifier.fillMaxWidth().padding(horizontal = theme.space.unit * 2).padding(bottom = theme.space.unit * 2)
      .background(if (entry.kind == WorkKind.Edit) theme.colors.blockquoteBg else theme.colors.card, theme.radius.fieldShape)
      .padding(theme.space.unit * 3),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    if (detail != null) {
      Column(Modifier.heightIn(max = theme.size.detailMaxHeight).verticalScroll(rememberScrollState())) {
        Txt(detail, type.captionMono, theme.colors.foregroundMuted)
      }
    }
    val exit = entry.exitCode
    if (exit != null && (entry.failed || exit != 0)) Txt("exit $exit", type.caption, theme.colors.dangerForeground)
    if (evidence != null) Evidence(entry, evidence, label, actions)
  }
}

@Composable
fun Reasoning(row: ReasoningRow, expanded: Boolean, onToggle: (String) -> Unit, actions: TranscriptActions? = null) {
  val theme = Fast.theme
  val type = theme.type
  val expandable = !row.text.isEmpty || (row.evidence != null && actions != null)
  Column(Modifier.fillMaxWidth().padding(bottom = theme.space.unit)) {
    WorkLine(
      glyph = Glyphs.Sparkle,
      label = remember(row.summary) { Words.say(row.summary) },
      live = row.streaming,
      failed = false,
      chevron = if (expandable) expanded else null,
      onClick = if (expandable) ({ onToggle(row.key) }) else null,
    )
    val evidence = row.evidence
    if (expanded && evidence != null && actions != null) {
      ExpandedReasoningBody(row, evidence, actions)
    } else if ((expanded || row.streaming) && !row.text.isEmpty) {
      Txt(
        if (expanded) remember(row) { row.text.toString() } else row.preview,
        type.footnote,
        theme.colors.foregroundMuted,
        Modifier.padding(start = theme.space.unit * 7, top = theme.space.unit / 2, bottom = theme.space.unit),
        maxLines = if (expanded) Int.MAX_VALUE else 4,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

private class OpenReasoning(val handle: EvidenceHandle?) : RememberObserver {
  init {
    handle?.watch(true)
  }

  override fun onRemembered() = Unit

  override fun onForgotten() {
    handle?.close()
  }

  override fun onAbandoned() {
    handle?.close()
  }
}

@Composable
private fun ExpandedReasoningBody(row: ReasoningRow, ref: dev.deepu.fast.core.present.EvidenceRef, actions: TranscriptActions) {
  val theme = Fast.theme
  val opened = remember(actions, row.itemId) {
    OpenReasoning(actions.evidence(WorkEntry(row.itemId, WorkKind.Reasoning, row.summary, null, false, false, null, ref)))
  }
  val handle = opened.handle
  val fallback = remember(row) { row.text.toString() }
  if (handle == null) {
    if (fallback.isNotEmpty()) {
      Txt(
        fallback,
        theme.type.footnote,
        theme.colors.foregroundMuted,
        Modifier.padding(start = theme.space.unit * 7, top = theme.space.unit / 2, bottom = theme.space.unit),
      )
    }
    return
  }
  LaunchedEffect(handle, ref) { handle.follow(ref) }
  val model by handle.model.collectAsState()
  val fullText = model.body?.sections?.firstOrNull()?.lines?.text?.takeIf { it.isNotEmpty() }
  val shown = fullText ?: fallback
  Column(
    Modifier.padding(start = theme.space.unit * 7, top = theme.space.unit / 2, bottom = theme.space.unit),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    if (shown.isNotEmpty()) {
      Txt(shown, theme.type.footnote, theme.colors.foregroundMuted)
    }
    if (fullText == null) {
      EvidenceWords.status(ref, model)?.let { status ->
        Txt(status, theme.type.caption, if (model.state == EvidenceState.Failed) theme.colors.dangerForeground else theme.colors.foregroundMuted)
      }
      EvidenceWords.again(model)?.let { label ->
        Txt(label, theme.type.labelMedium, theme.colors.primaryText, Modifier.tap(onClick = handle::retry).padding(vertical = theme.space.unit), maxLines = 1)
      }
    }
  }
}

/** Who wrote a message the user did not, and the thread to open when this client can reach it. */
data class AuthorLine(val text: String, val open: ThreadRef?)

@Composable
fun Subagent(row: SubagentRow, open: Modifier?) {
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
    Modifier.fillMaxWidth().then(open ?: Modifier).heightIn(min = theme.size.workRowMinHeight).padding(bottom = theme.space.unit),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    Icon(Glyphs.Robot, colors.iconMuted, theme.size.iconSmall)
    Txt(remember(row.title) { Words.say(row.title) }, type.footnoteMedium, colors.foreground, Modifier.weight(1f), maxLines = 1)
    val start = row.startedAtEpochMs
    if (start != null) SubagentElapsed(start, row.endedAtEpochMs)
    Txt(label, type.label, colors.foregroundMuted, maxLines = 1)
    Dot(dot, theme.space.unit * 2)
    if (open != null) Icon(Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
  }
}

@Composable
@NonRestartableComposable
private fun SubagentElapsed(start: Long, endedAt: Long?) {
  val end = endedAt ?: LocalTicker.current.now.value
  Txt(Format.elapsed(start, end), Fast.type.label, Fast.colors.foregroundMuted, maxLines = 1)
}

private fun PlanRow.fileText(): String = text.toString().trimEnd() + "\n"

@Composable
fun PlanCard(row: PlanRow, actions: TranscriptActions) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.cardShape
  Column(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit * 3)
      .background(colors.cardAlt, shape)
      .border(theme.size.hairline, colors.border, shape)
      .padding(theme.space.cardPad),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
  ) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt("Proposed plan", theme.type.bodyBold, colors.foreground, Modifier.weight(1f))
      if (!row.streaming) {
        SmallIcon(Glyphs.Copy, "Copy plan") { copyToClipboard(context, row.fileText()) }
        SmallIcon(Glyphs.Share, "Share plan") { scope.launch(Dispatchers.Main.immediate) { shareText(context, row.fileText()) } }
        SmallIcon(Glyphs.SelectText, "Select text") { actions.onRead(Reading("Proposed plan", null, TextLines.of(row.text.toString()), mono = false)) }
      }
    }
    val blocks = row.blocks
    if (blocks != null) MarkdownBlocks(blocks, theme.assistantMd, unfinishedLine = row.streaming && row.text.hasUnfinishedTableRow())
    else Txt(remember(row) { row.text.toString() }, theme.type.body, colors.foreground)
  }
}

@Composable
@NonRestartableComposable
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
      Txt("Error", type.footnoteMedium, colors.statusRose, maxLines = 1)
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
    Txt(row.text, theme.type.labelMedium, color, Modifier.weight(1f))
  }
  val signIn = row.mcpSignIn
  val request = row.peerRequest
  val reviewThread = remember(row.itemId) { request?.threadId }
  val thread = signIn?.threadId ?: request?.threadId ?: reviewThread ?: return
  val environment = LocalImageHost.current ?: return
  val app = LocalContext.current.applicationContext as? FastApp ?: return
  val ref = ThreadRef(environment, thread)
  val active = app.activeThread.collectAsStateWithLifecycle().value
  if (active != null && active != ref) return
  key(ref, row.itemId) {
    if (signIn != null && !signIn.providerThreadId.isNullOrBlank()) {
      McpSignInAction(signIn) { app.core.mcpSignInHost(ref, row.itemId, signIn) }
    }
    if (request != null || reviewThread != null) {
      PeerRequestAction(request) { scope -> app.core.peerLinksStore(scope, ref) }
    }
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
  val labelStyle = theme.type.labelMedium
  Row(
    Modifier.fillMaxWidth().padding(horizontal = theme.space.unit, vertical = theme.space.unit).padding(bottom = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    Rule(colors.separator, Modifier.weight(1f))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit)) {
      Icon(glyph, colors.iconMuted, theme.size.iconTiny)
      val label = remember(row.label) { Words.say(row.label) }
      if (row.active) ShimmerText(label, labelStyle)
      else Txt(label, labelStyle, if (row.failed) colors.dangerForeground else colors.foregroundMuted, maxLines = 1)
    }
    Rule(colors.separator, Modifier.weight(1f))
  }
}

@Composable
@NonRestartableComposable
private fun Rule(color: Color, modifier: Modifier) {
  Box(modifier.height(Fast.size.hairline).background(color))
}

@Composable
fun Unsupported(row: UnsupportedRow) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.fieldShape
  Row(
    Modifier
      .fillMaxWidth()
      .padding(bottom = theme.space.unit * 2)
      .border(theme.size.hairline, colors.border, shape)
      .padding(theme.space.unit * 3),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    Icon(Glyphs.AlertCircle, colors.iconMuted, theme.size.iconSmall)
    Column(Modifier.weight(1f)) {
      Txt(remember(row.title) { Words.say(row.title) }, theme.type.footnoteMedium, colors.foreground, maxLines = 1)
      Txt("Not in this app yet", theme.type.label, colors.foregroundMuted, maxLines = 1)
    }
  }
}
