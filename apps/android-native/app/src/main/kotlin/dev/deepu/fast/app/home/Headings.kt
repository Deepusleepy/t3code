package dev.deepu.fast.app.home

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.present.ProjectFolderBlock

@Composable
internal fun FolderHeader(block: ProjectFolderBlock, onToggle: () -> Unit) {
  val theme = Fast.theme
  Row(
    Modifier.padding(horizontal = theme.space.rowOuterH).fillMaxWidth()
      .clip(theme.radius.buttonShape).tap(onClick = onToggle).heightIn(min = 52.dp)
      .semantics { stateDescription = if (block.collapsed) "Collapsed" else "Expanded" }
      .padding(horizontal = theme.space.rowPadH),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.iconTextGap),
  ) {
    ProjectChip(block.scope.title, size = 24.dp)
    Txt(block.scope.title, theme.type.bodyMedium, theme.colors.foreground, Modifier.weight(1f), maxLines = 1)
    if (block.hasHiddenActivity) Dot(theme.colors.primaryText, 7.dp)
    Txt((block.hiddenCount + block.rows.size).toString(), theme.type.labelMediumTnum, theme.colors.foregroundMuted)
    Icon(if (block.collapsed) Glyphs.ChevronRight else Glyphs.ChevronDown, theme.colors.iconMuted, theme.size.iconTiny)
  }
}

@Composable
internal fun PreviewToggle(block: ProjectFolderBlock, onToggle: () -> Unit) {
  Pressable(onToggle, Modifier.padding(horizontal = Fast.space.rowOuterH).fillMaxWidth().clip(Fast.radius.buttonShape).heightIn(min = 48.dp)) {
    Txt(if (block.canShowLess) "Show less" else "Show more", Fast.type.labelMedium, Fast.colors.primaryText)
  }
}
