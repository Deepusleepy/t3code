package dev.deepu.fast.app.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.deepu.fast.core.present.HomeSection
import dev.deepu.fast.core.present.ProjectGroupingMode
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.present.NamedGroup

internal val Laptop = Glyph("M5 5h14a1 1 0 0 1 1 1v11H4V6a1 1 0 0 1 1 -1 M2 20h20")
internal val Monitor = Glyph("M4 3h16a2 2 0 0 1 2 2v11a2 2 0 0 1 -2 2H4a2 2 0 0 1 -2 -2V5a2 2 0 0 1 2 -2 M12 18v4 M8 22h8")
private val Sort = Glyph("M7 9l5 -5 5 5 M7 15l5 5 5 -5")
private val Sliders = Glyph("M2 5h10 M18 5h4 M2 12h4 M12 12h10 M2 19h10 M18 19h4 M12 5a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M6 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0 M12 19a3 3 0 1 0 6 0a3 3 0 1 0 -6 0")
private val Rocket = Glyph("M9 10C12 4 17 2 22 2c0 5-2 10-8 13z M9 10H3l3 -4 6 -1 M14 15v6l4 -3 1 -6 M7 14q-4 0 -5 7 7 -1 7 -5z M16 8a1 1 0 1 0 2 0a1 1 0 1 0 -2 0")

@Composable
@NonRestartableComposable
internal fun ComputerIcon(label: String, small: Boolean = false) {
  val portable = label.contains("book", true) || label.contains("laptop", true)
  Icon(if (portable) Laptop else Monitor, Fast.colors.foregroundMuted, if (small) 14.dp else 18.dp, strokeWidth = 1.6f)
}

@Composable
@NonRestartableComposable
internal fun GroupIcon(name: String, icon: String?) {
  if (icon == "rocket") Icon(Rocket, Fast.colors.primaryText, 20.dp, strokeWidth = 1.6f)
  else ProjectChip(name.take(1))
}

internal enum class ChatAction { Select, Arrange, Folders, Working, Rows, NewGroup, Commands, Pair, Archive }

@Composable
internal fun ChatActionsMenu(
  folders: Boolean,
  working: Boolean,
  groups: List<NamedGroup>,
  dismiss: () -> Unit,
  manage: (String) -> Unit,
  action: (ChatAction) -> Unit,
) {
  AnchoredMenu(262.dp, 126.dp, dismiss) {
    @Composable
    fun item(text: String, glyph: Glyph, target: ChatAction, checked: Boolean? = null) {
      val icon: @Composable () -> Unit = { Icon(glyph, Fast.colors.glassMuted, 19.dp, strokeWidth = 1.65f) }
      if (checked == null) FastMenuItem(text, leading = icon) { action(target) }
      else MenuToggle(text, checked, icon) { action(target) }
    }
    item("Select threads", Glyphs.CheckCircle, ChatAction.Select)
    item("Arrange threads", Sort, ChatAction.Arrange)
    item("Group by project", Glyphs.Folder, ChatAction.Folders, folders)
    item("Working section", Glyphs.Working, ChatAction.Working, working)
    item("Thread rows", Sliders, ChatAction.Rows)
    MenuHeading("Groups", divider = true)
    for (group in groups) key(group.groupId) {
      FastMenuItem(group.name, leading = { GroupIcon(group.name, group.icon) }) { manage(group.groupId) }
    }
    item("New group…", Glyphs.Plus, ChatAction.NewGroup)
    item("Pair a host", Laptop, ChatAction.Pair)
    item("Command palette", Glyphs.Terminal, ChatAction.Commands)
    item("Archived threads", Glyphs.Archive, ChatAction.Archive)
  }
}

@Composable
internal fun ThreadRowOptions(
  prefs: HomePrefs,
  mode: ProjectGroupingMode,
  changeMode: (ProjectGroupingMode) -> Unit,
  archive: () -> Unit,
  pair: () -> Unit,
  commands: () -> Unit,
  dismiss: () -> Unit,
) {
  val rows = prefs.rows
  FastSheet(true, dismiss) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp)) {
      Txt("Thread rows", Fast.type.secondaryHeader, Fast.colors.foreground)
      GroupedCard {
        GroupedRow("Computer", trailing = { FastSwitch(rows.computer, { prefs.update(rows.copy(computer = it)) }) })
        GroupedDivider()
        GroupedRow("Provider", trailing = { FastSwitch(rows.provider, { prefs.update(rows.copy(provider = it)) }) })
      }
      GroupedCard(header = "Group projects by") {
        for (choice in ProjectGroupingMode.entries) {
          val label = when (choice) {
            ProjectGroupingMode.Repository -> "Repository"
            ProjectGroupingMode.RepositoryPath -> "Subfolder"
            ProjectGroupingMode.Separate -> "Checkout"
          }
          GroupedRow(label, trailing = {
            if (mode == choice) Icon(Glyphs.Check, Fast.colors.foreground, 18.dp)
          }, onClick = { changeMode(choice) })
        }
      }
      GroupedCard {
        GroupedRow("Archived threads", onClick = archive)
        GroupedRow("Pair a host", onClick = pair)
        GroupedRow("Command palette", onClick = commands)
      }
    }
  }
}

@Composable
internal fun ArrangeThreads(items: List<HomeItem>, prefs: HomePrefs, dismiss: () -> Unit) {
  val sections = remember(items) {
    val result = linkedMapOf<String, MutableList<Pair<String, String>>>()
    for (item in items) when (item) {
      is HomeItem.Group -> result.getOrPut("Groups · ${item.block.section}") { mutableListOf() }.add(item.key to item.block.name)
      is HomeItem.Thread -> if (!item.grouped) {
        val title = if (item.section == HomeSection.NotConfirmed) "Not confirmed" else item.section.name
        result.getOrPut(title) { mutableListOf() }.add(item.key to item.row.displayTitle())
      }
      is HomeItem.Folder -> result.getOrPut("Projects") { mutableListOf() }.add(item.key to item.block.scope.title)
      else -> Unit
    }
    result
  }
  FastSheet(true, dismiss) {
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt("Arrange threads", Fast.type.secondaryHeader, Fast.colors.foreground, Modifier.weight(1f))
      Pressable({ prefs.update(prefs.rows.copy(order = emptyList())) }, Modifier.heightIn(min = 44.dp)) {
        Txt("Reset", Fast.type.inboxAction, Fast.colors.primaryText)
      }
    }
    LazyColumn(Modifier.weight(1f, fill = false)) {
      for ((label, rows) in sections) {
        item(label, "heading") { SectionHeading(label, rows.size) }
        itemsIndexed(rows, key = { _, row -> row.first }, contentType = { _, _ -> "move" }) { index, (_, title) ->
          fun move(to: Int) {
            val order = rows.map { it.first }.toMutableList()
            order.add(to, order.removeAt(index))
            prefs.update(prefs.rows.copy(order = order + (prefs.rows.order - order.toSet())))
          }
          Row(Modifier.groupRow(index == 0, index == rows.lastIndex).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(title, Fast.type.chatRow, Fast.colors.foreground, Modifier.weight(1f), maxLines = 1)
            IconButton(Glyphs.ChevronUp, "Move $title up", { move(index - 1) }, enabled = index > 0)
            IconButton(Glyphs.ChevronDown, "Move $title down", { move(index + 1) }, enabled = index < rows.lastIndex)
          }
        }
      }
    }
    FastButton("Done", ButtonTone.Primary, dismiss, Modifier.fillMaxWidth().padding(16.dp))
  }
}
