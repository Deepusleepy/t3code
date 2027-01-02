package dev.deepu.fast.app.home

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.present.ProjectFolderBlock

@Composable
@NonRestartableComposable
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
@NonRestartableComposable
internal fun PreviewToggle(block: ProjectFolderBlock, onToggle: () -> Unit) {
  Pressable(onToggle, Modifier.padding(horizontal = Fast.space.rowOuterH).fillMaxWidth().clip(Fast.radius.buttonShape).heightIn(min = 48.dp)) {
    Txt(if (block.canShowLess) "Show less" else "Show more", Fast.type.labelMedium, Fast.colors.primaryText)
  }
}

@Composable
internal fun GroupHeading(
  name: String,
  icon: String?,
  count: Int,
  expanded: Boolean,
  separated: Boolean,
  manage: () -> Unit,
  toggle: () -> Unit,
) {
  val rotation = animateFloatAsState(if (expanded) 90f else 0f, tween(160), label = "Expand group")
  Row(Modifier.padding(top = if (separated) 4.dp else 0.dp, start = 20.dp, end = 12.dp)
    .fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).fillMaxHeight().fastClickable(FastPressFeedback.Selection, onClick = toggle)
      .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Icon(Glyphs.ChevronRight, Fast.colors.iconMuted, 12.dp, Modifier.graphicsLayer { rotationZ = rotation.value })
      Txt(name, Fast.type.label.copy(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold),
        Fast.colors.foreground, Modifier.weight(1f, fill = false), maxLines = 1)
      Txt(count.toString(), Fast.type.meta.copy(fontSize = 12.sp, lineHeight = 16.sp), Fast.colors.foregroundMuted)
    }
    IconButton(Glyphs.Dots, "Manage group $name", manage, Modifier.size(44.dp), Fast.colors.iconMuted, iconSize = 14.dp)
  }
}
