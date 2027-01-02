package dev.deepu.fast.app.review

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.theme.*
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*

private val failed = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0 M9 9l6 6 M15 9l-6 6")
private val warning = Glyph("M12 3l10 17H2z M12 9v4 M12 16h.01")
private val workflow = Glyph("M4 3h6v6H4z M14 15h6v6h-6z M7 9v5a4 4 0 0 0 4 4h3")
private val issue = Glyph("M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0 M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0")
private val mobile = Glyph("M7 2h10a1 1 0 0 1 1 1v18a1 1 0 0 1 -1 1H7a1 1 0 0 1 -1 -1V3a1 1 0 0 1 1 -1 M11 18h2")
private val web = Glyph("M3 5h18v14H3z M3 9h18 M6 7h.1 M9 7h.1")
private val storage = Glyph("M3 6a9 3 0 1 0 18 0a9 3 0 1 0 -18 0 M3 6v12a9 3 0 0 0 18 0V6 M3 12a9 3 0 0 0 18 0")
private val book = Glyph("M4 3h13a2 2 0 0 1 2 2v16H6a2 2 0 0 1 -2 -2z M4 17h15 M8 7h7 M8 11h5")

@Composable
private fun RepositoryMark(repo: String) {
  val glyph = when {
    repo.contains("mobile", true) -> mobile
    repo.contains("web", true) -> web
    repo.contains("docs", true) -> book
    repo.contains("ingest", true) -> storage
    repo.endsWith("-api", true) -> Glyphs.Terminal
    else -> null
  }
  if (glyph == null) ProjectChip(repo, size = 17.dp)
  else {
    val ink = projectMonogramInk(remember(repo) { projectMonogramColor(repo) }, Fast.colors.isDark)
    Icon(glyph, ink, 15.dp, Modifier.background(ink.copy(alpha = .14f), RoundedCornerShape(4.dp)).padding(1.dp))
  }
}

internal fun labelColor(label: PullRequestLabel): Color = when (label.name.lowercase()) {
  "bug" -> Color(0xFFE5484D)
  "feature" -> Color(0xFF25A65A)
  "mobile" -> Color(0xFF368BF5)
  "composer" -> Color(0xFFA06BE8)
  else -> label.color?.removePrefix("#")?.takeIf { it.length == 6 }?.toIntOrNull(16)
    ?.let { Color(it or 0xff000000.toInt()) } ?: projectMonogramColor(label.name)
}

@Composable
@NonRestartableComposable
internal fun PullRow(entry: PullRequestEntry, checks: ChecksState?, stale: Boolean, enabled: Boolean, host: String? = null, open: () -> Unit) {
  val colors = Fast.colors
  val repo = entry.key.repository.substringAfterLast('/')
  val status = when {
    entry.mergeability == "conflicting" -> Triple(warning, colors.warningForeground, "Conflicts")
    checks == ChecksState.Failing -> Triple(failed, colors.statusRose, "Failing")
    checks == ChecksState.Pending -> Triple(Glyphs.Working, colors.statusSky, "Pending")
    entry.viewerReviewRequested -> Triple(Glyphs.Eye, colors.iconMuted, "Review requested")
    checks == ChecksState.Passing -> Triple(Glyphs.CheckCircle, colors.statusDone, "Passing")
    else -> null
  }
  Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).fastClickable(Press.Row, enabled, open).padding(horizontal = 14.dp, vertical = 11.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      Icon(Glyphs.PullRequest, colors.iconMuted, 18.dp, Modifier.padding(top = 2.dp).semantics { contentDescription = entry.state.name; stateDescription = checks?.name.orEmpty() })
      if (entry.viewerReviewRequested) Dot(colors.primaryText, 8.dp, Modifier.padding(top = 12.dp))
    }
    Column(Modifier.weight(1f)) {
      Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Txt(entry.title, Fast.type.chatRow, colors.foreground, Modifier.weight(1f), maxLines = 2)
        if (status != null) Icon(status.first, status.second, 15.dp, Modifier.padding(top = 3.dp).semantics { contentDescription = status.third })
        if (entry.updatedAt.isPresent) PullAgeText(entry.updatedAt.epochMs)
      }
      Row(Modifier.heightIn(min = 22.dp), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        Row(Modifier.weight(1f), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
          RepositoryMark(repo)
          Txt(repo, Fast.type.footnote, colors.foregroundMuted, Modifier.weight(1f, false), maxLines = 1)
          Txt("#${entry.key.number}", Fast.type.footnote, colors.foregroundMuted)
          entry.author?.let { Txt("· ${it.login}", Fast.type.footnote, colors.foregroundMuted, Modifier.weight(1f, false), maxLines = 1) }
        }
        if (entry.statsLoaded) ChangeCounts(entry.additions, entry.deletions)
      }
      if (host != null) Txt(host, Fast.type.caption, colors.foregroundMuted, maxLines = 1)
      if (stale) Txt("Out of date", Fast.type.caption, colors.warningForeground)
    }
  }
}

@Composable
@NonRestartableComposable
private fun PullAgeText(epochMs: Long) {
  Txt(pullAge(epochMs), Fast.type.labelTnum, Fast.colors.foregroundMuted)
}

@Composable
internal fun IssueRowContent(entry: IssueEntry, stale: Boolean, enabled: Boolean, host: String? = null, open: () -> Unit) {
  val colors = Fast.colors
  val tint = if (entry.state.category == IssueCategory.Open) colors.statusDone else colors.statusIndigo
  Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).fastClickable(Press.Row, enabled, open).padding(horizontal = 14.dp, vertical = 11.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    Box(Modifier.padding(top = 2.dp).size(18.dp).semantics { contentDescription = entry.state.name }, contentAlignment = Alignment.Center) {
      Icon(Glyphs.Circle, tint, 18.dp)
      Dot(tint, 5.dp)
    }
    Column(Modifier.weight(1f)) {
      Txt(entry.title, Fast.type.chatRow, colors.foreground, maxLines = 2)
      val repo = entry.ref.scope.scope.substringAfterLast('/')
      val meta = listOfNotNull("$repo ${entry.displayKey}", host, entry.author?.login, if (stale) "Out of date" else null)
      Txt(meta.joinToString(" · "), Fast.type.footnote, colors.foregroundMuted, maxLines = 1)
      Row(Modifier.padding(top = 3.dp).heightIn(min = 21.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Row(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) {
          entry.labels.take(3).forEach { label ->
            val color = remember(label) { labelColor(label) }
            Txt(label.name, Fast.type.caption.copy(fontSize = 12.sp), lerp(color, colors.foreground, if (colors.isDark) .46f else .38f),
              Modifier.background(color.copy(alpha = .16f), CircleShape).padding(horizontal = 9.dp, vertical = 2.dp), maxLines = 1)
          }
        }
        if (entry.commentCount > 0) {
          Icon(Glyphs.Message, colors.iconMuted, 14.dp)
          Txt(entry.commentCount.toString(), Fast.type.labelTnum, colors.foregroundMuted, Modifier.semantics {
            contentDescription = if (entry.commentCount == 1) "1 comment" else "${entry.commentCount} comments"
          })
        }
      }
    }
    if (entry.updatedAt.isPresent) Txt(ageLabel(entry.updatedAt.epochMs), Fast.type.labelTnum, colors.foregroundMuted)
  }
}

@Composable
@NonRestartableComposable
internal fun WorkflowRow(kind: String, status: String, title: String, description: String?, time: String?, subject: String?, pull: Boolean = kind.contains("pull request", true) || subject?.contains("/pull/") == true, open: () -> Unit) {
  val colors = Fast.colors
  Column(Modifier.fillMaxWidth().heightIn(min = 127.dp).fastClickable(Press.Row, onClick = open).padding(14.dp), Arrangement.spacedBy(6.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      Icon(workflow, colors.iconMuted, 18.dp)
      Txt(kind, Fast.type.label, colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
      Txt(status, Fast.type.labelMedium, when (status) {
        "Needs you" -> colors.warningForeground
        "Paused", "Failed" -> colors.statusRose
        else -> colors.foregroundMuted
      })
    }
    Txt(title, Fast.type.chatRow, colors.foreground, maxLines = 2)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(description.orEmpty(), Fast.type.label, colors.foregroundMuted, Modifier.weight(1f), maxLines = 2)
      if (time != null) Txt(time, Fast.type.labelTnum, colors.foregroundMuted)
    }
    if (!subject.isNullOrBlank()) Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
      Icon(if (pull) Glyphs.PullRequest else issue, colors.primaryText, 16.dp)
      Txt(subject, Fast.type.footnoteMedium, colors.primaryText, Modifier.weight(1f, false), maxLines = 1)
      Icon(Glyphs.ChevronRight, colors.primaryText, 14.dp)
    }
  }
}
