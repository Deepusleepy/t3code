package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.layout.layout
import dev.deepu.fast.app.PerfMarksItem
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AssistantBlock
import dev.deepu.fast.app.ui.AssistantMessage
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.ContextDivider
import dev.deepu.fast.app.ui.ErrorLine
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Notice
import dev.deepu.fast.app.ui.PlanCard
import dev.deepu.fast.app.ui.Reasoning
import dev.deepu.fast.app.ui.RunFold
import dev.deepu.fast.app.ui.Subagent
import dev.deepu.fast.app.ui.Unsupported
import dev.deepu.fast.app.ui.UserBubble
import dev.deepu.fast.app.ui.WorkGroup
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.markdown.MdCode
import dev.deepu.fast.core.markdown.MdHeading
import dev.deepu.fast.core.markdown.MdImage
import dev.deepu.fast.core.markdown.MdList
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.markdown.MdQuote
import dev.deepu.fast.core.markdown.MdRule
import dev.deepu.fast.core.markdown.MdTable
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.DividerRow
import dev.deepu.fast.core.present.ErrorRow
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.PlanRow
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.SubagentRow
import dev.deepu.fast.core.present.UnsupportedRow
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.present.WorkGroupRow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/**
 * The list items of [rows]: one per row, except the row keyed [splitKey], which renders one item
 * per markdown block while it has more than one. Every item knows the row that owns it.
 */
@Immutable
class TranscriptItems(val rows: List<FeedRow>, splitKey: String?) {
  private val split: Int
  private val blocks: Int

  init {
    var at = -1
    var size = 1
    if (splitKey != null) {
      for (index in rows.indices.reversed()) {
        if (rows[index].key == splitKey) {
          at = index
          break
        }
      }
      val parts = (rows.getOrNull(at) as? AssistantMessageRow)?.blocks?.size ?: 0
      if (parts > 1) size = parts else at = -1
    }
    split = at
    blocks = size
  }

  val count: Int = rows.size + blocks - 1

  fun rowIndexOf(item: Int): Int =
    when {
      split < 0 || item <= split -> item
      item < split + blocks -> split
      else -> item - blocks + 1
    }

  fun blockOf(item: Int): Int = if (split >= 0 && item >= split && item < split + blocks) item - split else WHOLE_ROW

  fun rowKeyOf(item: Int): String = rows[rowIndexOf(item)].key

  fun keyOf(item: Int): String {
    val block = blockOf(item)
    val key = rowKeyOf(item)
    return if (block <= 0) key else "$BLOCK_PREFIX$block:$key"
  }

  fun indexOfKey(key: String): Int {
    if (split >= 0) {
      val cut = blockNumberEnd(key, rows[split].key)
      val block = if (cut > 0) key.substring(BLOCK_PREFIX.length, cut).toIntOrNull() ?: 0 else 0
      if (block > 0) return split + block.coerceAtMost(blocks - 1)
    }
    for (index in rows.indices.reversed()) {
      if (rows[index].key == key) return if (split in 0 until index) index + blocks - 1 else index
    }
    return -1
  }

  fun contentTypeOf(item: Int): Int {
    val row = rows[rowIndexOf(item)]
    val block = blockOf(item)
    if (block >= 0 && row is AssistantMessageRow) {
      return when (row.blocks?.get(block)) {
        is MdParagraph -> TYPE_BLOCK_PARAGRAPH
        is MdHeading -> TYPE_BLOCK_HEADING
        is MdCode -> TYPE_BLOCK_CODE
        is MdList -> TYPE_BLOCK_LIST
        is MdQuote -> TYPE_BLOCK_QUOTE
        is MdTable -> TYPE_BLOCK_TABLE
        is MdRule -> TYPE_BLOCK_RULE
        is MdImage -> TYPE_BLOCK_IMAGE
        null -> TYPE_ASSISTANT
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
    private const val BLOCK_PREFIX = "block:"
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

    const val WHOLE_ROW = -1

    fun isItemOf(itemKey: String, rowKey: String): Boolean = itemKey == rowKey || blockNumberEnd(itemKey, rowKey) > 0

    private fun blockNumberEnd(itemKey: String, rowKey: String): Int {
      val end = itemKey.length - rowKey.length - 1
      val isBlockOfRow =
        end > BLOCK_PREFIX.length && itemKey.startsWith(BLOCK_PREFIX) && itemKey.indexOf(':', BLOCK_PREFIX.length) == end &&
          itemKey.regionMatches(end + 1, rowKey, 0, rowKey.length)
      return if (isBlockOfRow) end else -1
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
)

private const val END_OFFSET = 1_000_000

private const val HISTORY_KEY = "history:"

@Stable
class TranscriptHandle internal constructor(val list: LazyListState, following: Boolean) {
  internal var following = following
  private var items: TranscriptItems? = null
  private var headerCount = 0
  private var followedRow: FeedRow? = null
  internal var lastHeight = -1
  internal var lastIndex = -1

  val atEnd: Boolean by derivedStateOf { !list.canScrollForward }

  fun scrollToEnd() {
    following = true
    if (lastIndex >= 0) list.requestScrollToItem(lastIndex, END_OFFSET)
  }

  fun followNextAppend() {
    following = true
  }

  internal fun update(next: TranscriptItems, nextHeaderCount: Int) {
    val previousHeaderCount = headerCount
    val previousLastIndex = lastIndex
    val changed = next !== items || nextHeaderCount != previousHeaderCount
    items = next
    headerCount = nextHeaderCount
    lastIndex = next.count - 1 + nextHeaderCount
    val last = next.rows.lastOrNull() ?: return
    val endChanged = last !== followedRow || lastIndex != previousLastIndex
    followedRow = last
    if (following) {
      if (endChanged) list.requestScrollToItem(lastIndex, END_OFFSET)
    } else if (changed) {
      keepReadingPosition(next, previousHeaderCount)
    }
  }

  private fun keepReadingPosition(next: TranscriptItems, previousHeaderCount: Int) {
    val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key != HISTORY_KEY } ?: return
    val key = anchor.key as? String ?: return
    val shifted = anchor.index - previousHeaderCount
    val target = if (shifted in 0 until next.count && next.keyOf(shifted) == key) shifted else next.indexOfKey(key).takeIf { it >= 0 } ?: return
    val index = target + headerCount
    if (index != anchor.index) list.requestScrollToItem(index, -anchor.offset)
  }
}

@Composable
fun rememberTranscriptHandle(): TranscriptHandle {
  val list = rememberLazyListState(Int.MAX_VALUE / 2, END_OFFSET)
  return rememberSaveable(list, saver = Saver(save = { it.following }, restore = { TranscriptHandle(list, it) })) { TranscriptHandle(list, true) }
}

@Composable
fun Transcript(
  rows: List<FeedRow>,
  older: OlderHistory,
  expanded: Set<String>,
  actions: TranscriptActions,
  handle: TranscriptHandle,
  modifier: Modifier,
) {
  val list = handle.list
  val theme = Fast.theme
  var held by remember { mutableStateOf<String?>(null) }
  val live = remember(rows) { TranscriptItems.streamingSplitKey(rows) }
  if (live != null && live != held) SideEffect { held = live }
  val items = remember(rows, live, held) { TranscriptItems(rows, live ?: held) }
  val headerCount = if (older != OlderHistory.None) 1 else 0
  SideEffect { handle.update(items, headerCount) }
  val currentLive by rememberUpdatedState(live)
  val currentItems by rememberUpdatedState(items)
  val currentHeaderCount by rememberUpdatedState(headerCount)
  LaunchedEffect(list) {
    snapshotFlow { list.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
      handle.following = !scrolling && !list.canScrollForward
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
  val canLoadOlder = older == OlderHistory.Available
  LaunchedEffect(list, canLoadOlder) {
    if (!canLoadOlder) return@LaunchedEffect
    snapshotFlow { list.firstVisibleItemIndex < 4 }.distinctUntilChanged().filter { it }.collect { loadOlder() }
  }
  LazyColumn(
    state = list,
    modifier =
      modifier.layout { measurable, constraints ->
        val height = constraints.maxHeight
        if (handle.lastHeight != height) {
          if (handle.lastHeight >= 0 && handle.following && handle.lastIndex >= 0) {
            list.requestScrollToItem(handle.lastIndex, END_OFFSET)
          }
          handle.lastHeight = height
        }
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
      },
    contentPadding =
      PaddingValues(start = theme.space.gutter, end = theme.space.gutter, top = theme.space.feedTop, bottom = theme.space.feedBottom),
  ) {
    if (older != OlderHistory.None) {
      item(key = HISTORY_KEY, contentType = TranscriptItems.TYPE_HISTORY) { HistoryHeader(older, actions.onLoadOlder) }
    }
    items(count = items.count, key = items::keyOf, contentType = items::contentTypeOf) { item ->
      val shownRows = items.rows
      val r = items.rowIndexOf(item)
      val row = shownRows[r]
      val next = shownRows.getOrNull(r + 1)
      val block = items.blockOf(item)
      val blocks = (row as? AssistantMessageRow)?.blocks
      PerfMarksItem({ items.contentTypeOf(item) }) {
        if (block >= 0 && blocks != null) {
          AssistantBlock(
            blocks[block],
            first = block == 0,
            last = block == blocks.lastIndex,
            final = !(row as AssistantMessageRow).streaming && (next == null || next is UserMessageRow || next is DividerRow),
          )
        } else {
          FeedRowView(row, next, expanded, actions)
        }
      }
    }
  }
}

@Composable
private fun HistoryHeader(older: OlderHistory, onLoadOlder: () -> Unit) {
  Box(Modifier.fillMaxWidth().padding(bottom = Fast.space.unit * 3), contentAlignment = Alignment.Center) {
    FastButton(
      when (older) {
        OlderHistory.Loading -> "Loading earlier activity"
        OlderHistory.Failed -> "Couldn't load earlier activity. Retry"
        else -> "Load earlier activity"
      },
      ButtonTone.Secondary,
      onClick = onLoadOlder,
      enabled = older != OlderHistory.Loading,
    )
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
    is AssistantMessageRow -> AssistantMessage(row, final = next == null || next is UserMessageRow || next is DividerRow)
    is RunFoldRow -> RunFold(row, row.open, actions.onToggleFold)
    is WorkGroupRow -> WorkGroup(row, expanded, actions.onToggle)
    is ReasoningRow -> Reasoning(row, row.key in expanded, actions.onToggle)
    is SubagentRow -> Subagent(row, row.childThreadId?.let { actions.open(ThreadRef(actions.environment, it)) })
    is PlanRow -> PlanCard(row)
    is ErrorRow -> ErrorLine(row)
    is NoticeRow -> Notice(row)
    is DividerRow -> ContextDivider(row)
    is UnsupportedRow -> Unsupported(row)
  }
}
