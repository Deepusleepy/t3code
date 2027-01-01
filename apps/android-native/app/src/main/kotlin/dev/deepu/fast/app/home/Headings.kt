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
import dev.deepu.fast.app.theme.Glyph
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

private val branches = Glyph(
  "M6 3a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0 -5 M6 16a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0 -5 " +
    "M18 6.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0 -5 M6 8v8 M18 11.5c0 3 -3 4 -7.5 4.5",
)

@Composable
internal fun GroupHeading(
  name: String,
  icon: String?,
  count: Int,
  expanded: Boolean,
  separated: Boolean,
  manage: () -> Unit,
  hasRows: Boolean = expanded,
  toggle: () -> Unit,
) {
  Row(
    Modifier.padding(top = if (separated) 12.dp else 0.dp).groupRow(true, !hasRows)
      .fillMaxWidth().heightIn(min = 48.dp).padding(start = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(Modifier.weight(1f).heightIn(min = 48.dp).tap(onClick = toggle)
      .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      GroupIcon(name, icon)
      Txt(name, Fast.type.inboxAction, Fast.colors.foreground, Modifier.weight(1f), maxLines = 1)
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(branches, Fast.colors.foregroundMuted, 15.dp)
        Txt(count.toString(), Fast.type.meta, Fast.colors.foregroundMuted)
      }
    }
    IconButton(Glyphs.Dots, "Manage group $name", manage, Modifier.size(36.dp), Fast.colors.iconMuted, iconSize = 18.dp)
    IconButton(if (expanded) Glyphs.ChevronDown else Glyphs.ChevronRight, if (expanded) "Collapse $name" else "Expand $name",
      toggle, Modifier.size(40.dp), Fast.colors.iconMuted, iconSize = 18.dp)
  }
}
