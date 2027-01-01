package dev.deepu.fast.app.home

import dev.deepu.fast.app.design.FastMotion
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos

internal suspend fun LazyListState.revealShelf(key: String, rowHeight: Int, count: Int) {
  withFrameNanos { }
  val info = layoutInfo
  val header = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return
  val top = info.viewportStartOffset + info.beforeContentPadding
  val bottom = info.viewportEndOffset - info.afterContentPadding
  val end = header.offset + header.size + rowHeight * minOf(2, count)
  val distance = minOf((end - bottom).coerceAtLeast(0), header.offset - top)
  if (distance != 0) animateScrollBy(distance.toFloat(), FastMotion.spec(FastMotion.LIST))
}
