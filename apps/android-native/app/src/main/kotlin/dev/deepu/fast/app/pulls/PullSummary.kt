package dev.deepu.fast.app.pulls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.review.ChangeCounts
import dev.deepu.fast.app.review.ageLabel
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*

@Composable
internal fun PullSummary(entry: PullRequestEntry, files: Int, openFiles: () -> Unit) {
  val colors = Fast.colors
  val tint = when (entry.state) {
    PullRequestState.Open -> colors.statusDone
    PullRequestState.Merged -> colors.statusIndigo
    PullRequestState.Closed -> colors.statusRose
    PullRequestState.Draft -> colors.foregroundMuted
  }
  Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
    Row(Modifier.heightIn(min = 36.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      Icon(Glyphs.PullRequest, tint, 16.dp)
      Txt(entry.state.name, Fast.type.footnoteMedium, tint, Modifier.weight(1f))
      Row(Modifier.clip(CircleShape).fastClickable(Press.Row, onClick = openFiles).heightIn(min = 36.dp),
        Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        ChangeCounts(entry.additions, entry.deletions)
        Txt(if (files == 1) "1 file" else "$files files", Fast.type.label, colors.foregroundMuted)
        Icon(Glyphs.ChevronRight, colors.iconMuted, 14.dp)
      }
    }
    Txt(entry.title, Fast.type.title.copy(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight(650),
      letterSpacing = (-.032f).em), colors.foreground)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
      val author = entry.author?.login
      if (author != null) ProjectChip(author)
      Txt(author.orEmpty(), Fast.type.labelMedium, colors.foreground, Modifier.weight(1f), maxLines = 1)
      if (entry.updatedAt.isPresent) Txt("Updated ${ageLabel(entry.updatedAt.epochMs)} ago", Fast.type.label, colors.foregroundMuted)
    }
    Txt("${entry.baseBranch}   ←   ${entry.headBranch}", Fast.type.label, colors.foregroundMuted, maxLines = 2)
  }
}

@Composable
internal fun PullStatusCard(entry: PullRequestEntry, summary: CheckSummary, checks: () -> Unit, discussion: () -> Unit,
  actions: @Composable ColumnScope.() -> Unit,
) {
  val colors = Fast.colors
  val complete = summary.state == ChecksState.Passing
  GroupedCard {
    StatusLine(when {
      summary.actionRequired > 0 -> "Workflow approvals required"
      summary.failed > 0 -> "Checks failed"
      summary.total == 0 -> "Checks"
      complete -> "Checks completed"
      else -> "Checks"
    }, if (complete) Glyphs.CheckCircle else Glyphs.Clock, "${summary.passed}/${summary.total}", checks)
    GroupedDivider()
    StatusLine(if (entry.viewerReviewRequested) "Your review is requested" else entry.reviewDecision?.words() ?: "Conversation",
      Glyphs.Eye, null, discussion)
    entry.mergeability?.let { state ->
      GroupedDivider()
      val title = when (state.lowercase()) {
        "conflicting" -> "Conflicts"
        "mergeable", "clean" -> "No conflicts with ${entry.baseBranch}"
        else -> state.replaceFirstChar { it.uppercase() }
      }
      StatusLine(title, Glyphs.Changes)
    }
    actions()
  }
}

@Composable
private fun StatusLine(title: String, icon: Glyph, value: String? = null, click: (() -> Unit)? = null) {
  val colors = Fast.colors
  Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (click != null) Modifier.fastClickable(Press.Row, onClick = click) else Modifier)
    .padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Icon(icon, if (icon == Glyphs.CheckCircle) colors.statusDone else colors.iconMuted, 19.dp)
    Txt(title, Fast.type.bodyMedium.copy(fontSize = 15.sp), colors.foreground, Modifier.weight(1f))
    if (value != null) Txt(value, Fast.type.labelTnum, colors.foregroundMuted)
    if (click != null) Icon(Glyphs.ChevronRight, colors.iconMuted, 16.dp)
  }
}

@Composable
internal fun MergeButton(squash: Boolean, enabled: Boolean, open: () -> Unit) {
  val colors = Fast.colors
  Row(Modifier.fillMaxWidth().height(44.dp).clip(CircleShape)
    .background(colors.foreground.copy(alpha = if (enabled) 1f else .45f))
    .fastClickable(Press.Circle, enabled, open), Arrangement.Center, Alignment.CenterVertically) {
    Icon(Glyphs.PullRequest, colors.screen, 16.dp)
    Spacer(Modifier.width(6.dp))
    Txt(if (squash) "Squash and merge" else "Merge pull request…", Fast.type.bodyMedium, colors.screen)
    Spacer(Modifier.width(10.dp))
    Icon(Glyphs.ChevronDown, colors.screen, 16.dp)
  }
}
