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
class TranscriptModel private constructor(val rows: List<FeedRow>, val foldToggled: Set<String>, private val starts: IntArray) {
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

    val Empty = TranscriptModel(emptyList(), emptySet(), IntArray(0))

    fun itemsFor(row: FeedRow): Int = if (row is AssistantMessageRow && row.blocks.size > 1) row.blocks.size else 1

    fun build(all: List<FeedRow>, foldToggled: Set<String>): TranscriptModel {
      var collapsed: HashSet<String>? = null
      for (row in all) {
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
      return TranscriptModel(rows, foldToggled, starts)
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
        item(key = HISTORY_KEY, contentType = HISTORY_KEY) { HistoryHeader(history, actions.onLoadOlder) }
      }
      items(
        count = model.count,
        key = model::keyOf,
        contentType = { item ->
          val r = model.rowIndexOf(item)
          val row = model.rows[r]
          if (row is AssistantMessageRow && TranscriptModel.itemsFor(row) > 1) row.blocks[model.blockOf(item, r)]::class else row::class
        },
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
