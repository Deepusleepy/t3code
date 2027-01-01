package dev.deepu.fast.app.settings

import dev.deepu.fast.app.theme.Personalization
import dev.deepu.fast.app.theme.PersonalizationPrefs
import dev.deepu.fast.app.theme.RowField
import dev.deepu.fast.app.theme.defaultLines
import dev.deepu.fast.app.theme.editableTabs
import dev.deepu.fast.app.theme.NavigationOrder
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.dock.navTab
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.palette.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.FastMenu
import dev.deepu.fast.app.ui.FastMenuItem
import dev.deepu.fast.app.ui.Txt

private val inset = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)
private val eyeOff = Glyph("M3 3l18 18 M9 5a12 12 0 0 1 13 7l-3 4 M14 19A12 12 0 0 1 2 12l3-4 M9 9a4 4 0 0 0 6 6")

@Composable
internal fun NavigationSettings(native: TabLayoutPrefs, prefs: PersonalizationPrefs, back: () -> Unit, customize: (() -> Unit)?) {
  val state by prefs.state.collectAsStateWithLifecycle()
  val layout = native.layout
  val saved = state.tabs?.takeIf { it.order == layout.order.filter { tab -> tab in editableTabs } &&
    it.shown == layout.visible.filter { tab -> tab in editableTabs } }
  NavigationTabs(saved ?: NavigationOrder.from(layout), back, customize, inlinePreview = false) { next ->
    native.arrange(next.order, next.shown)
    prefs.update { it.copy(tabs = next) }
  }
}

@Composable
internal fun NavigationTabs(order: NavigationOrder, back: () -> Unit, customize: (() -> Unit)? = null, inlinePreview: Boolean = true, change: (NavigationOrder) -> Unit) {
  SettingsPage("Navigation tabs", null, back) {
    item("tabs", "order") {
      SettingsCard(inset, "Tab order",
        "The first three tabs appear beside Settings. Switch between Pull requests, Issues and Workflows by tapping the page title.") {
        order.order.forEachIndexed { index, tab ->
          key(tab) {
            if (index > 0) SettingDivider(0.dp)
            val label = if (tab == TabDestination.Pulls) "Pull requests" else tab.name
            val hidden = tab in order.hidden
            val detail = when {
              hidden -> "Hidden"
              tab in order.shown -> "Tab ${order.shown.indexOf(tab) + 1}"
              tab == TabDestination.Issues && TabDestination.Pulls in order.shown -> "In Pull requests"
              tab == TabDestination.Pulls && TabDestination.Issues in order.shown -> "In Issues"
              else -> "In Settings"
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Txt(label, Fast.type.body, if (hidden) Fast.colors.foregroundMuted else Fast.colors.foreground)
                Txt(detail, Fast.type.label, Fast.colors.foregroundMuted)
              }
              TabControl(if (hidden) eyeOff else Glyphs.Eye, if (hidden) "Show $label" else "Hide $label") { change(order.toggle(tab)) }
              TabControl(Glyphs.ArrowUp, "Move $label up", index > 0) { change(order.move(index, -1)) }
              TabControl(Glyphs.ArrowUp, "Move $label down", index < order.order.lastIndex, 180f) { change(order.move(index, 1)) }
            }
          }
        }
      }
    }
    item("reset", "reset") {
      SettingsGroupCard(inset) { TextAction("Reset tabs") { change(NavigationOrder()) } }
    }
    if (inlinePreview) item("dock", "preview") {
      Row(inset.fillMaxWidth().height(58.dp).glassSurface(GlassStyle.Control, 29.dp, Fast.colors.control, stretch = true)
        .padding(4.dp).semantics { contentDescription = "Tab preview" }) {
        order.preview.forEach { tab ->
          val nav = tab.navTab({}) {}
          val selected = tab == TabDestination.Settings
          Box(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = nav.label }
            .then(if (selected) Modifier.background(Fast.colors.cardAlt, CircleShape) else Modifier),
            contentAlignment = Alignment.Center) {
            Icon(nav.glyph, if (selected) Fast.colors.primaryText else Fast.colors.foreground, 24.dp)
          }
        }
      }
    }
    if (customize != null) item("current", "current") {
      SettingsGroupCard(inset) {
        SettingRow("Customize tabs", onClick = customize)
      }
    }
  }
}

@Composable
private fun TabControl(glyph: Glyph, label: String, enabled: Boolean = true, angle: Float = 0f, click: () -> Unit) {
  Box(Modifier.size(44.dp).alpha(if (enabled) 1f else .35f).clip(RoundedCornerShape(12.dp)).background(Fast.colors.cardAlt)
    .fastClickable(FastPressFeedback.Row, enabled, click).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
    Icon(glyph, Fast.colors.foreground, 19.dp, Modifier.rotate(angle), strokeWidth = 1.65f)
  }
}

@Composable
private fun TextAction(label: String, click: () -> Unit) {
  Box(Modifier.fillMaxWidth().heightIn(min = 50.dp).fastClickable(FastPressFeedback.Row, onClick = click)
    .padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
    Txt(label, Fast.type.body, Fast.colors.primaryText)
  }
}

private val lineNames = listOf("Top", "Middle", "Bottom", "Hidden")
private val swipes = listOf("Settle", "Pin", "Copy thread", "Mark unread", "Snooze")

@Composable
internal fun ThreadRows(
  state: Personalization, update: ((Personalization) -> Personalization) -> Unit,
  folders: Boolean, loaded: Boolean, setFolders: (Boolean) -> Unit, back: () -> Unit,
) {
  SettingsPage("Thread rows", null, back) {
    item("preview", "preview") {
      var reverse by remember { mutableStateOf(false) }
      SettingsCard(inset, "Preview") {
        PairChoice("One environment", "Multiple environments", state.multiple) { selected -> update { it.copy(multiple = selected) } }
        for (sample in if (reverse) listOf(2, 0, 1) else listOf(0, 1, 2)) {
          SettingDivider()
          RowExample(state, sample)
        }
        SettingDivider()
        TextAction("Randomize") { reverse = !reverse }
      }
    }
    item("layout", "layout") {
      SettingsCard(inset, "Layout", "Tap any item to move it between lines or reorder it.") {
        state.lines.forEachIndexed { line, fields ->
          if (line > 0) SettingDivider()
          Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Txt(lineNames[line], Fast.type.label, Fast.colors.foregroundMuted)
            if (fields.isEmpty()) Txt(if (line == 3) "No hidden items" else "Empty", Fast.type.footnote, Fast.colors.foregroundMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
              fields.forEachIndexed { index, field ->
                key(field) {
                  var open by remember { mutableStateOf(false) }
                  fun move(to: Int, position: Int? = null) {
                    open = false
                    update { current ->
                      val lines = current.lines.map { it.toMutableList() }
                      lines.forEach { it.remove(field) }
                      lines[to].add(position ?: lines[to].size, field)
                      current.copy(lines = lines)
                    }
                  }
                  Box {
                    Box(Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).background(Fast.colors.cardAlt)
                      .fastClickable(FastPressFeedback.Row) { open = true }.padding(horizontal = 12.dp),
                      contentAlignment = Alignment.Center) {
                      Txt(field.label, Fast.type.footnoteMedium, Fast.colors.foreground)
                    }
                    FastMenu(open, { open = false }) {
                      FastMenuItem("Move left", enabled = index > 0) { move(line, index - 1) }
                      FastMenuItem("Move right", enabled = index < fields.lastIndex) { move(line, index + 1) }
                      lineNames.forEachIndexed { target, label ->
                        if (target != line) FastMenuItem("Move to $label") { move(target) }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
    item("height", "height") {
      SettingsCard(inset, "Row height") {
        PairChoice("Fit each thread", "Same height", state.sameHeight) { value -> update { it.copy(sameHeight = value) } }
        SettingDivider()
        TextAction("Reset to default") { update { it.copy(lines = defaultLines, sameHeight = true) } }
      }
    }
    item("swipe", "swipe") {
      SettingsCard(inset, "Swipe actions", "Swipe left for the first action or right for the second. Snooze opens a time picker.") {
        for (full in listOf(true, false)) {
          var open by remember { mutableStateOf(false) }
          val selected = if (full) state.fullSwipe else state.secondSwipe
          Box {
            SettingRow(if (full) "Full swipe" else "Second button", value = selected, onClick = { open = true })
            FastMenu(open, { open = false }) {
              swipes.filter { full || it != state.fullSwipe }.forEach { action ->
                FastMenuItem(action, action == selected) {
                  open = false
                  update {
                    if (full) it.copy(fullSwipe = action, secondSwipe = if (action == it.secondSwipe) it.fullSwipe else it.secondSwipe)
                    else it.copy(secondSwipe = action)
                  }
                }
              }
            }
          }
          SettingDivider()
        }
        TextAction("Reset swipe actions") { update { it.copy(fullSwipe = "Settle", secondSwipe = "Snooze") } }
      }
    }
    item("folders", "switch") {
      SettingsGroupCard(inset) { SwitchRow("Group by folder", folders, loaded, change = setFolders) }
    }
  }
}

@Composable
private fun PairChoice(first: String, second: String, selected: Boolean, change: (Boolean) -> Unit) {
  Row(Modifier.selectableGroup().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    listOf(first, second).forEachIndexed { index, label ->
      val active = selected == (index == 1)
      Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp))
        .background(if (active) Fast.colors.surfaceTertiary else Fast.colors.cardAlt)
        .selectable(active, interactionSource = null, indication = FastPressFeedback.Row, role = Role.RadioButton) { change(index == 1) }
        .padding(6.dp), contentAlignment = Alignment.Center) {
        Txt(label, Fast.type.labelMedium, Fast.colors.foreground)
      }
    }
  }
}

@Composable
private fun RowExample(state: Personalization, sample: Int) {
  val alternate = sample == 1
  val title = when (sample) {
    0 -> "Fix scroll position"
    1 -> "Review the new layout"
    else -> "Resume interrupted uploads after reconnecting to the workspace"
  }
  Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
    state.lines.take(3).forEach { line ->
      val visible = line.filter { it != RowField.Environment || state.multiple }
      if (visible.isNotEmpty() || (state.sameHeight && line.isNotEmpty())) {
        Row(Modifier.fillMaxWidth().heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(7.dp)) {
          visible.forEach { field ->
            when (field) {
              RowField.ProjectIcon -> Icon(Glyphs.Folder, Fast.colors.primaryText, 18.dp)
              RowField.Title -> Txt(title, Fast.type.bodyMedium,
                Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
              RowField.Spacer -> Spacer(Modifier.weight(1f))
              RowField.Agent -> ProviderMark(if (alternate) "claudeAgent" else "codex", size = 16.dp)
              else -> Txt(when (field) {
                RowField.Time -> when (sample) { 0 -> "2m"; 1 -> "Working"; else -> "1h" }
                RowField.Environment -> if (alternate) "Studio PC" else "MacBook Pro"
                RowField.Project -> if (sample == 2) "Mobile" else "Website"
                RowField.Branch -> "main"
                RowField.Subagents -> "2 agents"
                RowField.Issues -> "#42"
                else -> if (alternate) "#123" else "#89"
              }, Fast.type.label, Fast.colors.foregroundMuted, maxLines = 1)
            }
          }
        }
      }
    }
  }
}
