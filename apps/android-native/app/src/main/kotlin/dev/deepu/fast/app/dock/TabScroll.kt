package dev.deepu.fast.app.dock

import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics

private val TabContent = SemanticsPropertyKey<Boolean>("TabContent")

internal fun Modifier.tabContent() = semantics { this[TabContent] = true }

internal fun View.scrollTabToTop() {
  val root = (this as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return
  root.scrollToFirst(false)
}

private fun SemanticsNode.scrollToFirst(inTab: Boolean): Boolean {
  val inside = inTab || config.getOrNull(TabContent) == true
  if (inside && config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null) {
    val scroll = config.getOrNull(SemanticsActions.ScrollToIndex)?.action
    if (scroll != null) return scroll(0)
  }
  return children.any { it.scrollToFirst(inside) }
}
