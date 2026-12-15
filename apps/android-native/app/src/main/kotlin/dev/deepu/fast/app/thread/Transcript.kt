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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AssistantBlock
import dev.deepu.fast.app.ui.AssistantMessage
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
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.HistoryState
import dev.deepu.fast.core.model.MdCode
import dev.deepu.fast.core.model.MdHeading
import dev.deepu.fast.core.model.MdImage
import dev.deepu.fast.core.model.MdList
import dev.deepu.fast.core.model.MdParagraph
import dev.deepu.fast.core.model.MdQuote
import dev.deepu.fast.core.model.MdRule
import dev.deepu.fast.core.model.MdTable
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkGroupRow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

fun RunFoldRow.expandedByDefault(): Boolean = kind == FoldKind.Working || kind == FoldKind.Pending

fun RunFoldRow.isExpanded(toggled: Set<String>): Boolean = expandedByDefault() xor (key in toggled)

@Immutable
class TranscriptModel private constructor(
  val rows: List<FeedRow>,
  val foldToggled: Set<String>,
  private val starts: IntArray,
  internal val sourceAll: List<FeedRow>,
) {
  val count: Int = if (rows.isEmpty()) 0 else starts[rows.lastIndex] + itemsFor(rows.last())

  fun rowIndexOf(item: Int): Int {
    var low = 0
    var high = rows.lastIndex
    while (low < high) {
      val mid = (low + high + 1) ushr 1
      if (starts[mid] <= item) low = mid else high = mid - 1
    }
    return low
  }

  fun blockOf(item: Int, rowIndex: Int): Int = item - starts[rowIndex]

  fun keyOf(item: Int): String {
    val r = rowIndexOf(item)
    val row = rows[r]
    return if (itemsFor(row) == 1) row.key else row.key + BLOCK_SEPARATOR + blockOf(item, r)
  }

  fun contentTypeOf(item: Int): Int {
    val r = rowIndexOf(item)
    val row = rows[r]
    if (row is AssistantMessageRow && row.blocks.size > 1) {
      return when (row.blocks[blockOf(item, r)]) {
        is MdParagraph -> TYPE_BLOCK_PARAGRAPH
        is MdHeading -> TYPE_BLOCK_HEADING
        is MdCode -> TYPE_BLOCK_CODE
        is MdList -> TYPE_BLOCK_LIST
        is MdQuote -> TYPE_BLOCK_QUOTE
        is MdTable -> TYPE_BLOCK_TABLE
        MdRule -> TYPE_BLOCK_RULE
        is MdImage -> TYPE_BLOCK_IMAGE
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

  fun indexOfKey(key: String): Int {
    for (r in rows.indices) {
      val rowKey = rows[r].key
      if (!key.startsWith(rowKey)) continue
      val block =
        when {
          key.length == rowKey.length -> 0
          key[rowKey.length] == BLOCK_SEPARATOR -> key.substring(rowKey.length + 1).toIntOrNull() ?: continue
          else -> continue
        }
      return starts[r] + block.coerceAtMost(itemsFor(rows[r]) - 1)
    }
    return -1
  }

  companion object {
    private const val BLOCK_SEPARATOR = '#'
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

    val Empty = TranscriptModel(emptyList(), emptySet(), IntArray(0), emptyList())

    fun itemsFor(row: FeedRow): Int = if (row is AssistantMessageRow && row.blocks.size > 1) row.blocks.size else 1

    fun build(all: List<FeedRow>, foldToggled: Set<String>, previous: TranscriptModel? = null): TranscriptModel {
      if (previous != null && previous.foldToggled == foldToggled) {
        if (all === previous.sourceAll) return previous
        val prevAll = previous.sourceAll
        if (all.size == prevAll.size && all.isNotEmpty()) {
          val lastIdx = all.size - 1
          val oldLast = prevAll[lastIdx]
          val newLast = all[lastIdx]
          if (
            oldLast !is RunFoldRow &&
              newLast !is RunFoldRow &&
              oldLast.foldKey == newLast.foldKey &&
              previous.rows.isNotEmpty() &&
              previous.rows.last() === oldLast
          ) {
            var prefixSame = true
            for (i in 0 until lastIdx) {
              if (all[i] !== prevAll[i]) {
                prefixSame = false
                break
              }
            }
            if (prefixSame) {
              val nextRows = ArrayList<FeedRow>(previous.rows)
              nextRows[nextRows.size - 1] = newLast
              return TranscriptModel(nextRows, foldToggled, previous.starts, all)
            }
          }
        }
      }
      var collapsed: HashSet<String>? = null
      for (i in all.indices) {
        val row = all[i]
        if (row is RunFoldRow && !row.isExpanded(foldToggled)) {
          val set = collapsed ?: HashSet<String>().also { collapsed = it }
          set += row.key
        }
      }
      val hidden = collapsed
      val rows = if (hidden == null) all else all.filter { row -> row.foldKey.let { it == null || it !in hidden } }
      val starts = IntArray(rows.size)
      var total = 0
      for (i in rows.indices) {
        starts[i] = total
        total += itemsFor(rows[i])
      }
      return TranscriptModel(rows, foldToggled, starts, all)
    }
  }
}

@Stable
class TranscriptActions(
  val onToggle: (String) -> Unit,
  val onToggleFold: (String) -> Unit,
  val onOpenWeb: () -> Unit,
  val onLoadOlder: () -> Unit,
  val onRetry: (MessageId) -> Unit,
  val onDiscard: (MessageId) -> Unit,
)

@Stable
interface TranscriptHandle {
  val atEnd: Boolean

  fun scrollToEnd()

  fun followNextAppend()
}

@Stable
interface TranscriptRenderer {
  @Composable fun rememberHandle(): TranscriptHandle

  @Composable
  fun Render(
    model: TranscriptModel,
    history: HistoryState,
    expanded: Set<String>,
    actions: TranscriptActions,
    handle: TranscriptHandle,
    modifier: Modifier,
  )
}

private const val END_OFFSET = 1_000_000

private const val HISTORY_KEY = "history"

private class ComposeHandle(val list: LazyListState, following: Boolean) : TranscriptHandle {
  var following = following
  var model = TranscriptModel.Empty
  var headerCount = 0
  var followedKey: String? = null
  var followedRevision: Long = -1
  var lastHeight = -1
  var lastIndex = -1

  override val atEnd: Boolean by derivedStateOf { !list.canScrollForward }

  override fun scrollToEnd() {
    following = true
    if (lastIndex >= 0) list.requestScrollToItem(lastIndex, END_OFFSET)
  }

  override fun followNextAppend() {
    following = true
  }

  fun update(next: TranscriptModel, nextHeaderCount: Int) {
    val previousHeaderCount = headerCount
    val previousLastIndex = lastIndex
    val changed = next !== model || nextHeaderCount != previousHeaderCount
    model = next
    headerCount = nextHeaderCount
    lastIndex = next.count - 1 + nextHeaderCount
    val last = next.rows.lastOrNull() ?: return
    val endChanged = last.key != followedKey || last.revision != followedRevision || lastIndex != previousLastIndex
    followedKey = last.key
    followedRevision = last.revision
    if (following) {
      if (endChanged) list.requestScrollToItem(lastIndex, END_OFFSET)
    } else if (changed) {
      keepReadingPosition(previousHeaderCount)
    }
  }

  private fun keepReadingPosition(previousHeaderCount: Int) {
    val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key != HISTORY_KEY } ?: return
    val key = anchor.key as? String ?: return
    val shifted = anchor.index - previousHeaderCount
    val target =
      if (shifted in 0 until model.count && model.keyOf(shifted) == key) shifted else model.indexOfKey(key).takeIf { it >= 0 } ?: return
    val index = target + headerCount
    if (index != anchor.index) list.requestScrollToItem(index, -anchor.offset)
  }
}

object ComposeTranscript : TranscriptRenderer {
  @Composable
  override fun rememberHandle(): TranscriptHandle {
    val list = rememberLazyListState(Int.MAX_VALUE / 2, END_OFFSET)
    return rememberSaveable(list, saver = Saver(save = { it.following }, restore = { ComposeHandle(list, it) })) { ComposeHandle(list, true) }
  }

  @Composable
  override fun Render(
    model: TranscriptModel,
    history: HistoryState,
    expanded: Set<String>,
    actions: TranscriptActions,
    handle: TranscriptHandle,
    modifier: Modifier,
  ) {
    val compose = handle as ComposeHandle
    val list = compose.list
    val theme = Fast.theme
    val headerCount = if (history != HistoryState.Complete) 1 else 0
    SideEffect { compose.update(model, headerCount) }
    LaunchedEffect(list) {
      snapshotFlow { list.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
        compose.following = !scrolling && !list.canScrollForward
      }
    }
    val loadOlder by rememberUpdatedState(actions.onLoadOlder)
    val canLoadOlder = history == HistoryState.HasOlder
    LaunchedEffect(list, canLoadOlder) {
      if (!canLoadOlder) return@LaunchedEffect
      snapshotFlow { list.firstVisibleItemIndex < 4 }.distinctUntilChanged().filter { it }.collect { loadOlder() }
    }
    LazyColumn(
      state = list,
      modifier =
        modifier.layout { measurable, constraints ->
          val height = constraints.maxHeight
          if (compose.lastHeight != height) {
            if (compose.lastHeight >= 0 && compose.following && compose.lastIndex >= 0) {
              list.requestScrollToItem(compose.lastIndex, END_OFFSET)
            }
            compose.lastHeight = height
          }
          val placeable = measurable.measure(constraints)
          layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        },
      contentPadding =
        PaddingValues(start = theme.space.gutter, end = theme.space.gutter, top = theme.space.feedTop, bottom = theme.space.feedBottom),
    ) {
      if (history != HistoryState.Complete) {
        item(key = HISTORY_KEY, contentType = TranscriptModel.TYPE_HISTORY) { HistoryHeader(history, actions.onLoadOlder) }
      }
      items(
        count = model.count,
        key = model::keyOf,
        contentType = model::contentTypeOf,
      ) { item ->
        val rows = model.rows
        val r = model.rowIndexOf(item)
        val row = rows[r]
        val next = rows.getOrNull(r + 1)
        if (row is AssistantMessageRow && TranscriptModel.itemsFor(row) > 1) {
          val block = model.blockOf(item, r)
          AssistantBlock(
            row.blocks[block],
            first = block == 0,
            last = block == row.blocks.lastIndex,
            final = !row.streaming && (next == null || next is UserMessageRow || next is DividerRow),
          )
        } else {
          FeedRowView(row, next, expanded, model.foldToggled, actions)
        }
      }
    }
  }
}

@Composable
private fun HistoryHeader(history: HistoryState, onLoadOlder: () -> Unit) {
  Box(Modifier.fillMaxWidth().padding(bottom = Fast.space.unit * 3), contentAlignment = Alignment.Center) {
    FastButton(
      when (history) {
        HistoryState.LoadingOlder -> "Loading earlier activity"
        HistoryState.OlderFailed -> "Couldn't load earlier activity. Retry"
        else -> "Load earlier activity"
      },
      ButtonTone.Secondary,
      onClick = onLoadOlder,
      enabled = history != HistoryState.LoadingOlder,
    )
  }
}

@Composable
private fun FeedRowView(row: FeedRow, next: FeedRow?, expanded: Set<String>, foldToggled: Set<String>, actions: TranscriptActions) {
  when (row) {
    is UserMessageRow ->
      UserBubble(
        row,
        groupedWithNext = next is UserMessageRow,
        expanded = row.key in expanded,
        onToggle = actions.onToggle,
        onRetry = actions.onRetry,
        onDiscard = actions.onDiscard,
      )
    is AssistantMessageRow -> AssistantMessage(row, final = next == null || next is UserMessageRow || next is DividerRow)
    is RunFoldRow -> RunFold(row, row.isExpanded(foldToggled), actions.onToggleFold)
    is WorkGroupRow -> WorkGroup(row, expanded, actions.onToggle)
    is ReasoningRow -> Reasoning(row, row.key in expanded, actions.onToggle)
    is SubagentRow -> Subagent(row)
    is PlanRow -> PlanCard(row)
    is ErrorRow -> ErrorLine(row)
    is NoticeRow -> Notice(row)
    is DividerRow -> ContextDivider(row)
    is UnsupportedRow -> Unsupported(row, actions.onOpenWeb)
  }
}
