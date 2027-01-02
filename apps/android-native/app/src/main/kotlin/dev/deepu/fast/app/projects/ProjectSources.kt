package dev.deepu.fast.app.projects

import dev.deepu.fast.app.ui.LocalConnectingHosts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.projects.AdminMachine

internal enum class ProjectSource(val title: String, val domain: String? = null) {
  New("New project"), Folder("Local folder"), Clone("Clone URL"),
  GitHub("GitHub", "github.com"), GitLab("GitLab", "gitlab.com"), Bitbucket("Bitbucket Cloud", "bitbucket.org"),
  GitCafe("GitCafe", "git.cafe"), Forgejo("Forgejo", "codeberg.org"), Azure("Azure DevOps", "dev.azure.com"),
  Cursor("Cursor Origin"), TanStack("TanStack Source", "source.tanstack.com"), DataCenter("Bitbucket Data Center");

  val forge get() = domain != null
  val label get() = if (forge) "$title repository" else title
  val detail get() = when (this) {
    New -> "Start a new Git repository from a name"
    Folder -> "Browse a folder on disk"
    Clone, Cursor, DataCenter -> "Clone from a remote URL"
    Azure -> "Clone Azure DevOps organization/project/repo"
    else -> "Clone $title owner/repo"
  }

  fun remote(input: String): String {
    val value = input.trim()
    if (!forge || "://" in value || value.startsWith("git@")) return value
    if (domain == null || value.any { it in "?#:@" }) return ""
    val parts = value.split('/')
    if (parts.any { it.isBlank() || it == "." || it == ".." }) return ""
    if (this == Azure) return if (parts.size == 3) "https://$domain/${parts[0]}/${parts[1]}/_git/${parts[2]}" else ""
    if (parts.size < 2) return ""
    return "https://$domain/$value"
  }
}

private val github = Glyph("M12 1a11 11 0 0 0-3.5 21.4c.55.1.75-.24.75-.53v-2.1c-3.1.68-3.75-1.3-3.75-1.3-.5-1.28-1.22-1.62-1.22-1.62-1-.68.08-.67.08-.67 1.1.08 1.68 1.14 1.68 1.14.99 1.68 2.58 1.2 3.21.9.1-.71.39-1.2.7-1.48-2.46-.28-5.05-1.23-5.05-5.47 0-1.2.43-2.2 1.14-2.97-.11-.28-.49-1.41.11-2.94 0 0 .93-.3 3.03 1.13a10.5 10.5 0 0 1 5.52 0c2.1-1.43 3.03-1.13 3.03-1.13.6 1.53.22 2.66.11 2.94.71.77 1.14 1.77 1.14 2.97 0 4.25-2.6 5.18-5.07 5.46.4.35.76 1.03.76 2.08v3.06c0 .3.2.64.76.53A11 11 0 0 0 12 1Z", true)
private val gitlab = Glyph("M0 13L4 1H5L8 9H16L19 1H20L24 13L12 23Z", true)
private val facets = Glyph("M0 13L12 20L24 13L12 23Z", true)
private val bucket = Glyph("M0 2H24L20 23H4Z M8 9L9 16H15L16 9Z", true)
private val cafe = Glyph("M2 2H22V22H2Z", true)
private val forgeTrunk = Glyph("M64 174V76a50 50 0 0 1 50 -50h20")
private val forgeBranch = Glyph("M64 174v-30a50 50 0 0 1 50 -50h20")

private val forgejoOrange = Color(0xFFFF6600)
private val forgejoRed = Color(0xFFD40000)
private val forgejoBranchStroke = Stroke(25f)
private val forgejoNodeStroke = Stroke(15f)

@Composable
private fun ForgejoMark() {
  Canvas(Modifier.size(19.dp)) {
    scale(size.width / 212f, pivot = Offset.Zero) {
      drawPath(forgeTrunk.path, forgejoOrange, style = forgejoBranchStroke)
      drawPath(forgeBranch.path, forgejoRed, style = forgejoBranchStroke)
      drawCircle(forgejoOrange, 18f, Offset(148f, 26f), style = forgejoNodeStroke)
      drawCircle(forgejoRed, 18f, Offset(148f, 94f), style = forgejoNodeStroke)
      drawCircle(forgejoRed, 18f, Offset(64f, 186f), style = forgejoNodeStroke)
    }
  }
}

private val azureLeft by lazy { PathParser().parsePathString("M116 73Q102 87 102 96V312Q102 346 72 344L30 341Q0 338 0 309V203Q0 189 11 178Z").toPath() }
private val azureBottom by lazy { PathParser().parsePathString("M501 366L373 473Q362 482 347 480L235 463V491C235 512 209 520 196 503L111 382C100 367 111 347 130 348L478 373Q491 374 501 366Z").toPath() }
private val azureRight by lazy { PathParser().parsePathString("M512 171V341Q512 356 501 366L373 473Q384 463 384 448V175Q384 146 414 143L480 139Q512 139 512 171Z").toPath() }
private val azureTop by lazy { PathParser().parsePathString("M384 126Q384 145 363 147L31 171Q19 172 11 178L116 73Q124 66 134 64L235 49V21C235 2 257 -7 271 6L378 110Q384 116 384 126Z").toPath() }
private val azureBlue = Color(0xFF367AF2)
private val azureNavy = Color(0xFF163697)
private val azureCyan = Color(0xFF26CFE8)
private val azureLeftBrush = Brush.verticalGradient(listOf(azureNavy, azureBlue), 157f, 413f)
private val azureBottomBrush = Brush.linearGradient(listOf(azureNavy, azureBlue), Offset(390f, 456f), Offset(107f, 320f))
private val azureRightBrush = Brush.verticalGradient(listOf(azureCyan, azureBlue, Color(0xFF2052CB)), 110f, 460f)
private val azureTopBrush = Brush.linearGradient(listOf(azureBlue, Color(0xFF0FAFFF), azureCyan), Offset(99f, 235f), Offset(353f, 15f))

@Composable
private fun AzureMark() {
  Canvas(Modifier.size(19.dp)) {
    scale(size.width / 512f, pivot = Offset.Zero) {
      drawPath(azureLeft, azureLeftBrush)
      drawPath(azureBottom, azureBottomBrush)
      drawPath(azureRight, azureRightBrush)
      drawPath(azureTop, azureTopBrush)
    }
  }
}

@Composable
@NonRestartableComposable
private fun SourceIcon(source: ProjectSource) {
  val muted = Fast.colors.foregroundMuted
  when (source) {
    ProjectSource.New -> Icon(Glyphs.Plus, muted, 24.dp)
    ProjectSource.Folder -> Icon(FolderIcon, muted, 19.dp)
    ProjectSource.Clone -> Icon(Glyphs.Link, muted, 18.dp)
    ProjectSource.GitHub -> Icon(github, muted, 19.dp)
    ProjectSource.GitLab -> Box {
      Icon(gitlab, Color(0xFFEA4727), 19.dp)
      Icon(facets, Color(0xFFFFA021), 19.dp)
    }
    ProjectSource.Bitbucket, ProjectSource.DataCenter -> Icon(bucket, Color(0xFF2684FF), 19.dp)
    ProjectSource.GitCafe -> Icon(cafe, Color(0xFFA78BFA), 19.dp)
    ProjectSource.Forgejo -> ForgejoMark()
    ProjectSource.Azure -> AzureMark()
    else -> Icon(BranchIcon, muted, 19.dp)
  }
}

@Composable
internal fun ProjectSources(
  hosts: List<AdminMachine>, current: AdminMachine?, close: () -> Unit,
  select: (AdminMachine) -> Unit, open: (ProjectSource) -> Unit,
) {
  SettingsPage("Add project", close, FastSurface.Chats) {
    Column(Modifier.widthIn(max = Fast.size.readableMaxWidth).fillMaxWidth().navigationBarsPadding()
      .verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp)) {
      SectionCard(header = "Environments") {
        if (hosts.isEmpty()) SectionRow("Waiting for computer…")
        hosts.forEachIndexed { index, machine ->
          if (index > 0) SectionDivider(43.dp)
          val active = machine.owner == current?.owner
          SectionRow(machine.label, Modifier.semantics { selected = active }, subtitle = when {
            machine.online -> null
            machine.owner.env in LocalConnectingHosts.current -> "Connecting…"
            else -> "Offline"
          },
            leading = { Icon(computerIcon(machine.label), Fast.colors.iconMuted, 17.dp) },
            trailing = { if (active) Icon(Glyphs.Check, Fast.colors.foreground, 19.dp) }, onClick = { select(machine) })
        }
      }
      if (current?.online == true) SectionCard {
        ProjectSource.entries.forEachIndexed { index, source ->
          if (index > 0) SectionDivider(43.dp)
          SectionRow(source.label, subtitle = source.detail, leading = { SourceIcon(source) }, onClick = { open(source) })
        }
      } else if (current != null) Txt("Choose a connected environment to add a project.", Fast.type.footnote, Fast.colors.foregroundMuted)
    }
  }
}
