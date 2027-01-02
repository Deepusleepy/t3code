package dev.deepu.fast.app.pulls

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.graphics.Color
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
import dev.deepu.fast.app.review.pullAge
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*

@Composable
@NonRestartableComposable
internal fun PullSummary(entry: PullRequestEntry, files: Int, manage: (() -> Unit)? = null, openFiles: () -> Unit) {
  val colors = Fast.colors
  val tint = when (entry.state) {
    PullRequestState.Open -> colors.statusDone
    PullRequestState.Merged -> colors.statusIndigo
    PullRequestState.Closed -> colors.statusRose
    PullRequestState.Draft -> colors.foregroundMuted
  }
  Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
    Row(Modifier.heightIn(min = 36.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      Row(Modifier.heightIn(min = 44.dp).clip(CircleShape).then(if (manage == null) Modifier else
        Modifier.semantics { contentDescription = "Manage PR" }.fastClickable(Press.Row, onClick = manage)),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Icon(Glyphs.PullRequest, tint, 17.dp)
        Txt(entry.state.name, Fast.type.footnoteMedium, tint)
        if (manage != null) Icon(Glyphs.ChevronDown, tint, 16.dp)
      }
      Spacer(Modifier.weight(1f))
      Row(Modifier.clip(CircleShape).fastClickable(Press.Row, onClick = openFiles).heightIn(min = 36.dp),
        Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        if (entry.statsLoaded) ChangeCounts(entry.additions, entry.deletions)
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
      if (entry.updatedAt.isPresent) Txt(pullAge(entry.updatedAt.epochMs, expanded = true), Fast.type.label, colors.foregroundMuted)
    }
    Txt("${entry.baseBranch}   ←   ${entry.headBranch}", Fast.type.label, colors.foregroundMuted, maxLines = 2)
  }
}

@Composable
internal fun PullStatusCard(entry: PullRequestEntry, summary: CheckSummary, checks: () -> Unit, discussion: () -> Unit,
  reviews: String? = null, manage: (() -> Unit)? = null, refresh: () -> Unit,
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
      Glyphs.Eye, reviews, discussion)
    entry.mergeability?.let { state ->
      GroupedDivider()
      val title = when (state.lowercase()) {
        "conflicting" -> "Conflicts"
        "mergeable", "clean" -> "No conflicts with ${entry.baseBranch}"
        else -> state.replaceFirstChar { it.uppercase() }
      }
      var expanded by remember { mutableStateOf(false) }
      StatusLine(title, if (state.equals("conflicting", true)) Glyphs.AlertCircle else Glyphs.Changes, trailing = {
        Box {
          IconButton(Glyphs.Dots, "Branch actions", { expanded = true }, tint = colors.iconMuted)
          FastMenu(expanded, { expanded = false }) {
            FastMenuItem("Refresh merge status") { expanded = false; refresh() }
            if (manage != null) FastMenuItem("Manage PR") { expanded = false; manage() }
          }
        }
      })
    }
    actions()
  }
}

@Composable
@NonRestartableComposable
private fun StatusLine(title: String, icon: Glyph, value: String? = null, click: (() -> Unit)? = null,
  trailing: (@Composable () -> Unit)? = null,
) {
  val colors = Fast.colors
  Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (click != null) Modifier.fastClickable(Press.Row, onClick = click) else Modifier)
    .padding(start = 16.dp, end = if (trailing == null) 16.dp else 4.dp, top = 4.dp, bottom = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Icon(icon, if (icon == Glyphs.CheckCircle) colors.statusDone else colors.iconMuted, 19.dp)
    Txt(title, Fast.type.bodyMedium.copy(fontSize = 15.sp), colors.foreground, Modifier.weight(1f))
    if (value != null) Txt(value, Fast.type.labelTnum, colors.foregroundMuted, Modifier.widthIn(max = 146.dp))
    trailing?.invoke()
    if (click != null) Icon(Glyphs.ChevronRight, colors.iconMuted, 16.dp)
  }
}

@Composable
private fun Modifier.mergeTarget(enabled: Boolean, click: () -> Unit): Modifier {
  val interaction = remember { MutableInteractionSource() }
  val pressed by interaction.collectIsPressedAsState()
  val focused by interaction.collectIsFocusedAsState()
  val opacity = animateFloatAsState(if (pressed) 1f else if (focused) .65f else 0f,
    tween(if (pressed) 52 else 134), label = "Merge press")
  val ink = if (Fast.colors.isDark) Color.Black else Color.White
  return clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = click)
    .drawWithContent {
      drawContent()
      if (enabled) drawRect(ink, alpha = .19f * opacity.value)
    }
}

@Composable
internal fun MergeButton(methods: Set<PullMethod>, enabled: Boolean, open: (PullMethod) -> Unit) {
  val colors = Fast.colors
  var method by remember(methods) { mutableStateOf(methods.find { it == PullMethod.Squash } ?: methods.firstOrNull()) }
  val current = method ?: return
  var expanded by remember { mutableStateOf(false) }
  val title = when (current) {
    PullMethod.Squash -> "Squash and merge"
    PullMethod.Merge -> "Merge pull request"
    PullMethod.Rebase -> "Rebase and merge"
    PullMethod.FastForward -> "Fast-forward"
  }
  Row(Modifier.fillMaxWidth().height(44.dp).clip(CircleShape)
    .background(colors.foreground.copy(alpha = if (enabled) 1f else .45f)), verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).fillMaxHeight().mergeTarget(enabled) { open(current) }.padding(horizontal = 8.dp),
      Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
      Icon(Glyphs.PullRequest, colors.screen, 16.dp)
      Txt(title, Fast.type.bodyMedium, colors.screen, maxLines = 1)
    }
    Spacer(Modifier.width(1.dp).height(24.dp).background(colors.screen.copy(alpha = .46f)))
    Box(Modifier.size(44.dp).semantics { contentDescription = "Merge method"; stateDescription = current.title }
      .mergeTarget(enabled) { expanded = true }, contentAlignment = Alignment.Center) {
      Icon(Glyphs.ChevronDown, colors.screen, 18.dp)
      FastMenu(expanded, { expanded = false }) {
        methods.forEach { option ->
          FastMenuItem(option.title, current == option) { method = option; expanded = false }
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun LabelHeading(edit: (() -> Unit)?) {
  Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
    Heading("Labels")
    Spacer(Modifier.weight(1f))
    if (edit != null) Txt("Edit", Fast.type.footnoteMedium, Fast.colors.primaryText,
      Modifier.fastClickable(Press.Row, onClick = edit).padding(12.dp))
  }
}

@Composable
@NonRestartableComposable
internal fun AgentActions(choose: (String) -> Unit) {
  GroupedCard {
    AgentAction("Work on this in a thread", Glyphs.Robot, choose)
    GroupedDivider()
    AgentAction("Ask a question", Glyphs.HelpCircle, choose)
    GroupedDivider()
    AgentAction("Explain this PR", Glyphs.Sparkle, choose)
  }
}

@Composable
@NonRestartableComposable
private fun AgentAction(label: String, icon: Glyph, choose: (String) -> Unit) {
  GroupedRow(label, leading = { Icon(icon, Fast.colors.iconMuted, 19.dp) }, onClick = { choose(label) })
}
