package dev.deepu.fast.app.thread

import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.PerfMarksItem
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastTheme
import dev.deepu.fast.app.theme.LocalFastTheme
import dev.deepu.fast.app.ui.AssistantBlockPiece
import dev.deepu.fast.app.ui.AssistantMessage
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.ContextDivider
import dev.deepu.fast.app.ui.CutBlock
import dev.deepu.fast.app.ui.ErrorLine
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.LocalCodeTextMeasurer
import dev.deepu.fast.app.ui.Notice
import dev.deepu.fast.app.ui.PlanCard
import dev.deepu.fast.app.ui.Reasoning
import dev.deepu.fast.app.ui.ReportScroll
import dev.deepu.fast.app.ui.RunFold
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.Subagent
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Unsupported
import dev.deepu.fast.app.ui.UserBubble
import dev.deepu.fast.app.ui.WorkGroup
import dev.deepu.fast.app.ui.hasUnfinishedTableRow
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.evidence.EvidenceHandle
import dev.deepu.fast.core.markdown.MdBlock
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.MdImage
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.markdown.MdQuote
import dev.deepu.fast.core.markdown.MdRule
import dev.deepu.fast.core.markdown.MdTable
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.PieceKind
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.ReplyPiece
import dev.deepu.fast.core.present.ReplyPieces
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkEntry
import dev.deepu.fast.core.present.WorkGroupRow
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.sidechat.ForkPoint
import kotlin.math.abs
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/**
 * The list items of [rows]: one per row, except a long finished reply, which is one item per
 * [ReplyPiece], and the row keyed [splitKey], which is one item per markdown block while it has more
 * than one. Every item knows the row that owns it.
 */
@Immutable
class TranscriptItems(val rows: List<FeedRow>, splitKey: String?) {
  private val pieces: Array<List<ReplyPiece>?>?
  private val starts: IntArray?

  init {
    val splitRow = if (splitKey == null) -1 else rows.indexOfLast { it.key == splitKey }
    var split: Array<List<ReplyPiece>?>? = null
    for (index in rows.indices) {
      val row = rows[index] as? AssistantMessageRow ?: continue
      val planned = row.pieces ?: (if (index == splitRow) ReplyPieces.ofBlocks(row.blocks) else null) ?: continue
      val held = split ?: arrayOfNulls<List<ReplyPiece>>(rows.size).also { split = it }
      held[index] = planned
    }
    pieces = split
    starts =
      split?.let { held ->
        IntArray(rows.size + 1).also { for (index in rows.indices) it[index + 1] = it[index] + (held[index]?.size ?: 1) }
      }
  }

  val count: Int = starts?.last() ?: rows.size

  fun rowIndexOf(item: Int): Int {
    val starts = starts ?: return item
    val at = starts.binarySearch(item)
    return if (at >= 0) at else -at - 2
  }

  /** The pieces of the reply [item] is part of, or null when the item is a whole row. */
  fun piecesOf(item: Int): List<ReplyPiece>? = pieces?.get(rowIndexOf(item))

  fun pieceIndexOf(item: Int): Int = starts?.let { item - it[rowIndexOf(item)] } ?: 0

  fun rowKeyOf(item: Int): String = rows[rowIndexOf(item)].key

  fun keyOf(item: Int): String {
    val key = rowKeyOf(item)
    val piece = pieceIndexOf(item)
    return if (piece == 0) key else "${piecesOf(item)!![piece].designator}:$key"
  }

  private fun startOf(row: Int): Int = starts?.get(row) ?: row

  fun indexOfKey(key: String): Int {
    val row = rows.indexOfLast { it.key == key }
    if (row >= 0) return startOf(row)
    val owner = ownerOf(key)
    val piece = pieces?.getOrNull(owner)?.let { ReplyPieces.indexOf(it, key.substring(0, ReplyPiece.designatorEnd(key))) } ?: -1
    return if (piece < 0) -1 else startOf(owner) + piece
  }

  private fun ownerOf(key: String): Int = if (ReplyPiece.designatorEnd(key) < 0) -1 else rows.indexOfLast { it is AssistantMessageRow && isItemOf(key, it.key) }

  /** Where a reader who was at [key] in [before] reads on here: the same item, or the same spot of a reply laid out differently since. -1 when its row is gone. */
  fun indexOfSpot(before: TranscriptItems?, key: String): Int {
    val exact = indexOfKey(key)
    if (exact >= 0) return exact
    val owner = ownerOf(key)
    val was = before?.indexOfKey(key) ?: -1
    if (owner < 0 || was < 0) return -1
    if (pieces?.get(owner) == null) return startOf(owner)
    val old = before!!.rows[before.rowIndexOf(was)] as? AssistantMessageRow ?: return -1
    return startOf(owner) + ReplyPieces.sameSpot(old, before.pieceIndexOf(was), rows[owner] as AssistantMessageRow)
  }

  fun contentTypeOf(item: Int): Int {
    val row = rows[rowIndexOf(item)]
    val piece = piecesOf(item)?.get(pieceIndexOf(item))
    if (piece != null && row is AssistantMessageRow) {
      return when (row.blocks?.getOrNull(piece.block)) {
        is MdParagraph -> TYPE_BLOCK_PARAGRAPH
        is MdHeading -> TYPE_BLOCK_HEADING
        is MdCode -> TYPE_BLOCK_CODE
        is MdList -> TYPE_BLOCK_LIST
        is MdQuote -> TYPE_BLOCK_QUOTE
        is MdTable -> TYPE_BLOCK_TABLE
        is MdRule -> TYPE_BLOCK_RULE
        is MdImage -> TYPE_BLOCK_IMAGE
        null -> TYPE_TEXT_PIECE
      }
    }
    return when (row) {
      is UserMessageRow -> TYPE_USER
      is AssistantMessageRow -> TYPE_ASSISTANT
      is RunFoldRow -> TYPE_RUN_FOLD
      is WorkGroupRow -> TYPE_WORK_GROUP
      is ReasoningRow -> TYPE_REASONING
      is SubagentRow -> TYPE_SUBAGENT
      is PlanRow -> TYPE_PLAN
      is ErrorRow -> TYPE_ERROR
      is NoticeRow -> TYPE_NOTICE
      is DividerRow -> TYPE_DIVIDER
      is UnsupportedRow -> TYPE_UNSUPPORTED
    }
  }

  companion object {
    internal const val TYPE_HISTORY = 0
    private const val TYPE_USER = 1
    private const val TYPE_ASSISTANT = 2
    private const val TYPE_RUN_FOLD = 3
    private const val TYPE_WORK_GROUP = 4
    private const val TYPE_REASONING = 5
    private const val TYPE_SUBAGENT = 6
    private const val TYPE_PLAN = 7
    private const val TYPE_ERROR = 8
    private const val TYPE_NOTICE = 9
    private const val TYPE_DIVIDER = 10
    private const val TYPE_UNSUPPORTED = 11
    private const val TYPE_BLOCK_PARAGRAPH = 100
    private const val TYPE_BLOCK_HEADING = 101
    private const val TYPE_BLOCK_CODE = 102
    private const val TYPE_BLOCK_LIST = 103
    private const val TYPE_BLOCK_QUOTE = 104
    private const val TYPE_BLOCK_TABLE = 105
    private const val TYPE_BLOCK_RULE = 106
    private const val TYPE_BLOCK_IMAGE = 107
    private const val TYPE_TEXT_PIECE = 108

    fun isItemOf(itemKey: String, rowKey: String): Boolean {
      if (itemKey == rowKey) return true
      val end = ReplyPiece.designatorEnd(itemKey)
      return end > 0 && itemKey.length - end - 1 == rowKey.length && itemKey.endsWith(rowKey)
    }

    fun streamingSplitKey(rows: List<FeedRow>): String? {
      for (index in rows.indices.reversed()) {
        val row = rows[index]
        if (row is AssistantMessageRow) return if (row.streaming && row.blocks != null) row.key else null
      }
      return null
    }
  }
}

@Stable
class TranscriptActions(
  val onToggle: (String) -> Unit,
  val onToggleFold: (String) -> Unit,
  val onLoadOlder: () -> Unit,
  val onRetry: (OperationModel) -> Unit,
  val onDiscard: (OperationModel) -> Unit,
  val onViewport: (firstRow: String, lastRow: String) -> Unit,
  val environment: EnvironmentId,
  val open: (ThreadRef) -> Modifier,
  val author: @Composable (MessageAuthor) -> AuthorLine,
  val evidence: (WorkEntry) -> EvidenceHandle? = { null },
  val onRead: (Reading) -> Unit = {},
  /** Whether something is drawn over the transcript, so nothing in it can be seen. */
  val covered: () -> Boolean = { false },
  val playback: @Composable (AssistantMessageRow, String) -> Unit = { _, _ -> },
  val citations: @Composable (String) -> Unit = {},
  val thread: ThreadRef? = null,
  val insert: ((String) -> Unit)? = null,
  val fork: ((ForkPoint.Reply, String) -> Unit)? = null,
  val onSide: (() -> Unit)? = null,
)

private const val END_OFFSET = 1_000_000

private const val HISTORY_KEY = "history:"

private const val LOAD_OLDER_WITHIN_ROWS = 4

@Stable
class TranscriptHandle internal constructor(val list: LazyListState, following: Boolean, private var caughtUp: Boolean, private val nowMs: () -> Long) {
  internal var following = following
  internal var locating = false
  private var items: TranscriptItems? = null
  private var headerCount = 0
  private var followedRow: FeedRow? = null
  private var shownAtMs: Long? = null
  private var asksForEnd = false
  private var isHeld = false
  private var wasTouched = false
  internal var lastHeight = -1
  internal var lastIndex = -1

  val atEnd: Boolean by derivedStateOf { !list.canScrollForward }

  fun scrollToEnd() {
    followNextAppend()
    if (lastIndex >= 0) list.requestScrollToItem(lastIndex, END_OFFSET)
  }

  fun followNextAppend() {
    following = true
    asksForEnd = true
  }

  internal fun held(isHeld: Boolean) {
    this.isHeld = isHeld
    if (!isHeld) return
    wasTouched = true
    asksForEnd = false
  }

  /** Follows again once the page rests at its end, whatever made it stop. */
  internal fun followsFromHere(): Boolean {
    if (locating) return false
    if (!isHeld && atEnd && !list.isScrollInProgress && list.layoutInfo.visibleItemsInfo.isNotEmpty()) following = true
    return following
  }

  internal fun update(next: TranscriptItems, nextHeaderCount: Int, isCurrent: Boolean, target: String? = null) {
    val previousHeaderCount = headerCount
    val previousLastIndex = lastIndex
    val previous = items
    val changed = next !== previous || nextHeaderCount != previousHeaderCount
    items = next
    headerCount = nextHeaderCount
    lastIndex = next.count - 1 + nextHeaderCount
    if (locating) {
      following = false
      if (target != null) {
        val index = next.indexOfKey(target)
        if (index >= 0) list.requestScrollToItem(index + nextHeaderCount)
      }
      return
    }
    val last = next.rows.lastOrNull() ?: return
    val endChanged = last !== followedRow || lastIndex != previousLastIndex
    followsFromHere()
    if (isLateNews(last)) following = false
    followedRow = last
    if (shownAtMs == null) shownAtMs = nowMs()
    if (isCurrent) caughtUp = true
    if (following) {
      if (endChanged) list.requestScrollToItem(lastIndex, END_OFFSET)
    } else if (changed) {
      keepReadingPosition(previous, next, previousHeaderCount)
    }
  }

  /** Whether [last] comes from an opened thread catching up once the reader is reading, so going to it would take the page away. */
  private fun isLateNews(last: FeedRow): Boolean {
    val shownAt = shownAtMs ?: return false
    return !caughtUp && !asksForEnd && followedRow?.key != last.key && (wasTouched || nowMs() - shownAt > CATCHES_UP_SILENTLY_MS)
  }

  internal fun saved() = booleanArrayOf(following, caughtUp)

  private fun keepReadingPosition(previous: TranscriptItems?, next: TranscriptItems, previousHeaderCount: Int) {
    val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key != HISTORY_KEY } ?: return
    val key = anchor.key as? String ?: return
    val shifted = anchor.index - previousHeaderCount
    if (shifted in 0 until next.count && next.keyOf(shifted) == key) {
      place(anchor, shifted + headerCount)
      return
    }
    val target = next.indexOfSpot(previous, key)
    if (target < 0) return
    val index = target + headerCount
    val listKeepsIt = list.firstVisibleItemIndex == anchor.index && abs(index - anchor.index) <= LIST_KEEPS_WITHIN && next.keyOf(target) == key
    if (!listKeepsIt) place(anchor, index)
  }

  private fun place(anchor: LazyListItemInfo, index: Int) {
    if (index != anchor.index) list.requestScrollToItem(index, -anchor.offset)
  }

  private companion object {
    /** A lazy list finds its first visible item again by key when it moved no further than this, without stopping a fling. */
    const val LIST_KEEPS_WITHIN = 100
  }
}

@Composable
fun rememberTranscriptHandle(nowMs: () -> Long = SystemClock::uptimeMillis): TranscriptHandle {
  val list = rememberLazyListState(Int.MAX_VALUE / 2, END_OFFSET)
  return rememberSaveable(list, saver = Saver(save = { it.saved() }, restore = { (following, caughtUp) -> TranscriptHandle(list, following, caughtUp, nowMs) })) {
    TranscriptHandle(list, following = true, caughtUp = false, nowMs)
  }
}

@Composable
fun Transcript(
  rows: List<FeedRow>,
  older: OlderHistory,
  expanded: Set<String>,
  actions: TranscriptActions,
  handle: TranscriptHandle,
  modifier: Modifier,
  isCurrent: Boolean = true,
  locating: Boolean = false,
  target: String? = null,
  core: T3Core? = null,
  topInset: Dp = 0.dp,
  bottomInset: Dp = 0.dp,
  showActions: Boolean = false,
  lastMessage: Boolean = false,
) {
  val scope = rememberCoroutineScope()
  var snap by remember { mutableStateOf<Job?>(null) }
  var distance by remember { mutableFloatStateOf(0f) }
  val peek by remember { derivedStateOf { distance > 0f } }
  var keepTimes by rememberSaveable { mutableStateOf(false) }
  val list = handle.list
  if (core != null) ReportScroll(core, list)
  val theme = Fast.theme
  val replyTheme = remember(theme) { theme.replyTheme() }
  var held by remember { mutableStateOf<String?>(null) }
  val live = remember(rows) { TranscriptItems.streamingSplitKey(rows) }
  if (live != null && live != held) SideEffect { held = live }
  val items = remember(rows, live, held) { TranscriptItems(rows, live ?: held) }
  val cuts = remember(handle, LocalDensity.current) { CutPool() }
  val codeMeasurer = rememberTextMeasurer(cacheSize = 16)
  val headerCount = if (older != OlderHistory.None) 1 else 0
  var opened by rememberSaveable { mutableStateOf(false) }
  val initial = if (!opened && lastMessage && !locating) rows.lastOrNull { it is UserMessageRow }?.key else null
  SideEffect {
    if (locating || rows.isNotEmpty()) opened = true
    handle.locating = locating || initial != null
    handle.update(items, headerCount, isCurrent, target ?: initial)
  }
  val currentLive by rememberUpdatedState(live)
  val currentItems by rememberUpdatedState(items)
  val currentHeaderCount by rememberUpdatedState(headerCount)
  val currentKeepTimes by rememberUpdatedState(keepTimes)
  val toggleTimes = remember { { keepTimes = !keepTimes } }
  val distanceProvider = remember { { distance } }
  fun releasePeek() {
    if (distance <= 0f) return
    snap?.cancel()
    snap = scope.launch { animate(distance, 0f, animationSpec = spring(dampingRatio = .92f)) { value, _ -> distance = value } }
  }
  val peekConnection = remember(scope) {
    object : NestedScrollConnection {
      override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (currentKeepTimes || source != NestedScrollSource.UserInput || distance <= 0f || available.x >= 0f) return Offset.Zero
        snap?.cancel()
        val consumed = available.x.coerceAtLeast(-distance)
        distance = (distance + consumed).coerceAtLeast(0f)
        return Offset(consumed, 0f)
      }

      override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (currentKeepTimes || source != NestedScrollSource.UserInput || available.x <= 0f) return Offset.Zero
        snap?.cancel()
        distance = (distance + available.x).coerceAtLeast(0f)
        return Offset(available.x, 0f)
      }

      override suspend fun onPreFling(available: Velocity): Velocity {
        if (distance > 0f) releasePeek()
        return Velocity.Zero
      }

      override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (distance > 0f) releasePeek()
        return Velocity.Zero
      }
    }
  }
  LaunchedEffect(list) {
    snapshotFlow { list.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
      handle.following = !handle.locating && !scrolling && !list.canScrollForward
    }
  }
  LaunchedEffect(list) {
    snapshotFlow {
        val key = held
        key != null && currentLive == null && !list.isScrollInProgress &&
          list.layoutInfo.visibleItemsInfo.none { item -> (item.key as? String)?.let { TranscriptItems.isItemOf(it, key) } == true }
      }
      .filter { it }
      .collect { held = null }
  }
  LaunchedEffect(list) {
    snapshotFlow {
        val shown = currentItems
        val offset = currentHeaderCount
        val visible = list.layoutInfo.visibleItemsInfo
        val first = (visible.firstOrNull { it.index >= offset }?.index ?: -1) - offset
        val last = (visible.lastOrNull()?.index ?: -1) - offset
        if (first < 0 || last < first || last >= shown.count) null else shown.rowKeyOf(first) to shown.rowKeyOf(last)
      }
      .distinctUntilChanged()
      .collect { range -> if (range != null) actions.onViewport(range.first, range.second) }
  }
  val loadOlder by rememberUpdatedState(actions.onLoadOlder)
  val canLoadOlder = !locating && older == OlderHistory.Available
  LaunchedEffect(list, canLoadOlder) {
    if (!canLoadOlder) return@LaunchedEffect
    snapshotFlow { currentItems.rowIndexOf(list.firstVisibleItemIndex - currentHeaderCount) < LOAD_OLDER_WITHIN_ROWS }.distinctUntilChanged().filter { it }.collect { loadOlder() }
  }
  val dock = LocalDockHeight.current
  val density = LocalDensity.current
  val padding = remember(theme.space, topInset, bottomInset, dock, density) {
    val base = PaddingValues(start = 18.dp, end = 18.dp, top = theme.space.feedTop + topInset, bottom = theme.space.feedBottom + bottomInset)
    object : PaddingValues by base {
      override fun calculateBottomPadding() = base.calculateBottomPadding() + with(density) { dock.intValue.toDp() }
    }
  }
  CompositionLocalProvider(LocalCodeTextMeasurer provides codeMeasurer) {
    LazyColumn(
      state = list,
      modifier =
        modifier.nestedScroll(peekConnection).pointerInput(keepTimes) {
          if (keepTimes) return@pointerInput
          val edge = 24.dp.toPx()
          val slop = viewConfiguration.touchSlop
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.position.x !in edge..(size.width - edge)) return@awaitEachGesture
            var claimed = false
            try {
              while (true) {
                val change = awaitPointerEvent(PointerEventPass.Main).changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                if (!claimed) {
                  if (!change.pressed || change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                  if (maxOf(abs(delta.x), abs(delta.y)) < slop) continue
                  if (abs(delta.y) >= abs(delta.x) * .92f || delta.x <= 0f) break
                  claimed = true
                }
                change.consume()
                snap?.cancel()
                distance = delta.x.coerceAtLeast(0f)
                if (!change.pressed) break
              }
            } finally {
              if (claimed || distance > 0f) releasePeek()
            }
          }
        }.pointerInput(handle) {
          awaitPointerEventScope { while (true) handle.held(awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) }
        }.layout { measurable, constraints ->
          val height = (constraints.maxHeight - topInset.roundToPx() - bottomInset.roundToPx() - dock.intValue).coerceAtLeast(0)
          if (handle.lastHeight != height) {
            if (handle.lastHeight >= 0 && handle.followsFromHere() && handle.lastIndex >= 0) {
              list.requestScrollToItem(handle.lastIndex, END_OFFSET)
            }
            handle.lastHeight = height
          }
          val placeable = measurable.measure(constraints)
          layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        },
      contentPadding = padding,
    ) {
      if (older != OlderHistory.None) {
        item(key = HISTORY_KEY, contentType = TranscriptItems.TYPE_HISTORY) { HistoryHeader(if (locating) OlderHistory.Loading else older, actions.onLoadOlder) }
      }
      items(count = items.count, key = items::keyOf, contentType = items::contentTypeOf) { item ->
        val shownRows = items.rows
        val r = items.rowIndexOf(item)
        val row = shownRows[r]
        val next = shownRows.getOrNull(r + 1)
        val pieces = items.piecesOf(item)
        PerfMarksItem({ items.contentTypeOf(item) }) {
          if (row is AssistantMessageRow && pieces != null) {
            val at = items.pieceIndexOf(item)
            val piece = pieces[at]
            val blocks = row.blocks
            val last = at == pieces.lastIndex
            val showTime = (peek || keepTimes) && last
            val fold = if (row.streaming) null else remember(row.key, r, shownRows.getOrNull(r - 1)) { shownRows.replyFold(r) }
            val rowLookup = remember(row.key, r) { { currentItems.rows.getOrNull(r)?.takeIf { it.key == row.key } ?: currentItems.rows.lastOrNull { it.key == row.key } } }
            if (blocks != null && piece.kind != PieceKind.Text) {
              val block = blocks[piece.block]
              val cut = if (block is MdCode || block is MdTable) cuts.getOrPut(row.key, piece.block) else null
              val split = piece.takeUnless { it.kind == PieceKind.Block }
              val part = if (split == null) block else remember(block, split) { split.slice(blocks) }
              val unfinishedLine = last && row.streaming && row.text.hasUnfinishedTableRow()
              AssistantPieceItem(
                rowKey = row.key,
                fold = fold,
                actions = actions,
                showTime = showTime,
                keepTimes = keepTimes,
                toggleTimes = toggleTimes,
                distance = distanceProvider,
                showActions = showActions && last,
                currentRow = rowLookup,
                replyTheme = replyTheme,
                block = block,
                piece = piece,
                part = part,
                first = at == 0,
                last = last,
                cut = cut,
                unfinishedLine = unfinishedLine,
              )
            } else {
              val sliced = remember(row.text, piece) { row.text.slice(piece.from, piece.to).removeSuffix("\n") }
              AssistantTextPieceItem(
                rowKey = row.key,
                fold = fold,
                actions = actions,
                showTime = showTime,
                keepTimes = keepTimes,
                toggleTimes = toggleTimes,
                distance = distanceProvider,
                showActions = showActions && last,
                currentRow = rowLookup,
                replyTheme = replyTheme,
                text = sliced,
                piece = piece,
                first = at == 0,
                last = last,
              )
            }
          } else if (row is UserMessageRow || row is AssistantMessageRow) {
            val showTime = peek || keepTimes
            val fold = if (row is AssistantMessageRow && !row.streaming) remember(row.key, r, shownRows.getOrNull(r - 1)) { shownRows.replyFold(r) } else null
            MessageActions(row, fold, actions, showTime, keepTimes, toggleTimes, distanceProvider, showActions) {
              if (row is AssistantMessageRow) {
                CompositionLocalProvider(LocalFastTheme provides replyTheme) {
                  AssistantMessage(row, final = false, actions)
                }
              } else if (row is UserMessageRow) {
                if (row.delivery == Delivery.Sent) SentBubble(row, row.key in expanded, actions)
                else FeedRowView(row, next, expanded, actions)
                if ("t3-citation://v1/" in row.text) actions.citations(row.text)
              }
            }
          } else FeedRowView(row, next, expanded, actions)
        }
      }
    }
  }
}

@Stable
private class CutPool(private val limit: Int = 64) {
  private val entries = object : LinkedHashMap<String, CutBlock>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CutBlock>): Boolean = size > limit
  }

  fun getOrPut(rowKey: String, block: Int): CutBlock {
    val key = "$block:$rowKey"
    return entries.getOrPut(key) { CutBlock() }
  }
}

@Composable
private fun AssistantPieceItem(
  rowKey: String,
  fold: RunFoldRow?,
  actions: TranscriptActions,
  showTime: Boolean,
  keepTimes: Boolean,
  toggleTimes: () -> Unit,
  distance: () -> Float,
  showActions: Boolean,
  currentRow: () -> FeedRow?,
  replyTheme: FastTheme,
  block: MdBlock,
  piece: ReplyPiece,
  part: MdBlock,
  first: Boolean,
  last: Boolean,
  cut: CutBlock?,
  unfinishedLine: Boolean,
) {
  MessageActions(
    rowKey = rowKey,
    isUser = false,
    time = fold?.endedAtEpochMs,
    fold = fold,
    actions = actions,
    showTime = showTime,
    keepTimes = keepTimes,
    toggleTimes = toggleTimes,
    distance = distance,
    showActions = showActions,
    currentRow = currentRow,
  ) {
    CompositionLocalProvider(LocalFastTheme provides replyTheme) {
      AssistantBlockPiece(block, piece, part, first, last, cut, unfinishedLine)
    }
  }
}

@Composable
private fun AssistantTextPieceItem(
  rowKey: String,
  fold: RunFoldRow?,
  actions: TranscriptActions,
  showTime: Boolean,
  keepTimes: Boolean,
  toggleTimes: () -> Unit,
  distance: () -> Float,
  showActions: Boolean,
  currentRow: () -> FeedRow?,
  replyTheme: FastTheme,
  text: String,
  piece: ReplyPiece,
  first: Boolean,
  last: Boolean,
) {
  MessageActions(
    rowKey = rowKey,
    isUser = false,
    time = fold?.endedAtEpochMs,
    fold = fold,
    actions = actions,
    showTime = showTime,
    keepTimes = keepTimes,
    toggleTimes = toggleTimes,
    distance = distance,
    showActions = showActions,
    currentRow = currentRow,
  ) {
    CompositionLocalProvider(LocalFastTheme provides replyTheme) {
      val theme = Fast.theme
      Box(
        Modifier
          .fillMaxWidth()
          .padding(
            top = if (first) 0.dp else if (piece.part == 0) theme.space.blockGap else 0.dp,
            bottom = if (!last) 0.dp else 8.dp,
          )
      ) {
        Txt(text, theme.type.body, theme.colors.foreground)
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun HistoryHeader(older: OlderHistory, onLoadOlder: () -> Unit) {
  Box(Modifier.fillMaxWidth().padding(bottom = Fast.space.unit * 3), contentAlignment = Alignment.Center) {
    if (older == OlderHistory.Loading) {
      SteppedShimmer("Loading earlier activity", Fast.type.footnoteMedium, Modifier.padding(vertical = Fast.space.unit * 3))
    } else {
      FastButton(
        if (older == OlderHistory.Failed) "Couldn't load earlier activity. Retry" else "Load earlier activity",
        ButtonTone.Secondary,
        onClick = onLoadOlder,
      )
    }
  }
}

@Composable
private fun FeedRowView(row: FeedRow, next: FeedRow?, expanded: Set<String>, actions: TranscriptActions) {
  when (row) {
    is UserMessageRow ->
      UserBubble(
        row,
        author = row.author?.let { actions.author(it) },
        groupedWithNext = next is UserMessageRow && next.author == null && row.author == null,
        expanded = row.key in expanded,
        onToggle = actions.onToggle,
        onRetry = actions.onRetry,
        onDiscard = actions.onDiscard,
        open = actions.open,
      )
    is AssistantMessageRow -> AssistantMessage(row, final = false, actions)
    is RunFoldRow -> RunFold(row, row.open, actions.onToggleFold)
    is WorkGroupRow -> {
      val relevant = if (row.entries.size == 1) {
        val k = "entry:" + row.entries[0].itemId.value
        if (k in expanded) remember(k) { setOf(k) } else emptySet()
      } else if (row.key !in expanded) {
        emptySet()
      } else {
        expanded
      }
      WorkGroup(row, relevant, actions)
    }
    is ReasoningRow -> Reasoning(row, row.key in expanded, actions.onToggle, actions)
    is SubagentRow -> Subagent(row, row.childThreadId?.let { actions.open(ThreadRef(actions.environment, it)) })
    is PlanRow -> PlanCard(row, actions)
    is ErrorRow -> ErrorLine(row)
    is NoticeRow -> Notice(row)
    is DividerRow -> ContextDivider(row)
    is UnsupportedRow -> Unsupported(row)
  }
}
