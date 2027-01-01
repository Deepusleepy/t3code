package dev.deepu.fast.app.dock

import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics

private val TabContent = SemanticsPropertyKey<Boolean>("TabContent")

internal fun Modifier.tabContent() = semantics { this[TabContent] = true }

internal suspend fun View.scrollTabToTop() {
  val root = (this as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return
  root.scrollToFirst(false)
}

private suspend fun SemanticsNode.scrollToFirst(inTab: Boolean): Boolean {
  val inside = inTab || config.getOrNull(TabContent) == true
  if (inside) {
    val axis = config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
    val scroll = config.getOrNull(SemanticsActions.ScrollByOffset)
    if (axis != null && scroll != null && (config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount ?: 0) > 0) {
      while (layoutInfo.isAttached && axis.value() > 0f) {
        if (scroll(Offset(0f, -axis.value())).y >= 0f) break
      }
      return true
    }
  }
  return children.any { it.scrollToFirst(inside) }
}
