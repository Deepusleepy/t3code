package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import dev.deepu.fast.app.theme.Fast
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

fun visibleRows(rows: List<FeedRow>, foldToggled: Set<String>): List<FeedRow> {
  var collapsed: HashSet<String>? = null
  for (row in rows) {
    if (row is RunFoldRow && !row.isExpanded(foldToggled)) {
      val set = collapsed ?: HashSet<String>().also { collapsed = it }
      set += row.key
    }
  }
  val hidden = collapsed ?: return rows
  return rows.filter { row -> row.foldKey.let { it == null || it !in hidden } }
}

@Stable
class TranscriptActions(
  val onToggle: (String) -> Unit,
  val onToggleFold: (String) -> Unit,
  val onOpenWeb: () -> Unit,
  val onLoadOlder: () -> Unit,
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
    rows: List<FeedRow>,
    history: HistoryState,
    expanded: Set<String>,
    foldToggled: Set<String>,
    actions: TranscriptActions,
    handle: TranscriptHandle,
    modifier: Modifier,
  )
}

private const val END_OFFSET = 1_000_000

private class ComposeHandle(val list: LazyListState) : TranscriptHandle {
  var followedKey: String? = null
  var followedRevision: Long = -1
  var forceFollow = false
  var lastHeight = -1
  var lastIndex = -1

  override val atEnd: Boolean by derivedStateOf { !list.canScrollForward }

  override fun scrollToEnd() {
    if (lastIndex >= 0) list.requestScrollToItem(lastIndex, END_OFFSET)
  }

  override fun followNextAppend() {
    forceFollow = true
  }
}

object ComposeTranscript : TranscriptRenderer {
  @Composable
  override fun rememberHandle(): TranscriptHandle {
    val list = rememberLazyListState(Int.MAX_VALUE / 2, END_OFFSET)
    return remember(list) { ComposeHandle(list) }
  }

  @Composable
  override fun Render(
    rows: List<FeedRow>,
    history: HistoryState,
    expanded: Set<String>,
    foldToggled: Set<String>,
    actions: TranscriptActions,
    handle: TranscriptHandle,
    modifier: Modifier,
  ) {
    val compose = handle as ComposeHandle
    val list = compose.list
    val theme = Fast.theme
    val last = rows.lastOrNull()
    val headerCount = if (history != HistoryState.Complete) 1 else 0
    SideEffect {
      compose.lastIndex = rows.lastIndex + headerCount
        if (last != null) {
        val endChanged = last.key != compose.followedKey || last.revision != compose.followedRevision
        val wasAtEnd = !list.canScrollForward || compose.followedKey == null
        if (endChanged && (wasAtEnd || compose.forceFollow)) {
          list.requestScrollToItem(compose.lastIndex, END_OFFSET)
          compose.forceFollow = false
        }
        compose.followedKey = last.key
        compose.followedRevision = last.revision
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
            if (compose.lastHeight >= 0 && !list.canScrollForward && compose.lastIndex >= 0) {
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
        item(key = "history", contentType = "history") { HistoryHeader(history, actions.onLoadOlder) }
      }
      items(
        count = rows.size,
        key = { rows[it].key },
        contentType = { rows[it]::class },
      ) { index ->
        val row = rows[index]
        val next = rows.getOrNull(index + 1)
        FeedRowView(row, next, expanded, foldToggled, actions)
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
    is UserMessageRow -> UserBubble(row, groupedWithNext = next is UserMessageRow, expanded = row.key in expanded, onToggle = actions.onToggle)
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
