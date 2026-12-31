package dev.deepu.fast.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.projects.ActionSheet
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.projects.visit
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.projects.*
import dev.deepu.fast.core.runtime.T3Core

private val workspaceModes = listOf(null, WorkspaceMode.Local, WorkspaceMode.Worktree)

@Composable
internal fun ComputerDefaults(core: T3Core, page: Setting, onPair: () -> Unit, back: () -> Unit) {
  val scope = rememberCoroutineScope()
  val store = remember(core) { core.projectAdmin(scope) }
  val computers = store.visit(AdminPage.Projects).hosts
  var selected by rememberSaveable { mutableStateOf<String?>(null) }
  val computer = computers.find { it.machine.owner.env.value == selected } ?: computers.firstOrNull()
  SettingsPage(page.title, null, back) {
    if (computer == null) {
      item(key = "empty", contentType = "empty") {
        Block {
          Txt("Connect a computer to manage these settings.", Fast.type.body, Fast.colors.foreground)
          FastButton("Connect a computer", ButtonTone.Primary, onPair)
        }
      }
      return@SettingsPage
    }
    val machine = computer.machine
    item(key = "computer", contentType = "computer") {
      SettingsCard(Modifier.padding(Fast.space.gutter), header = "Computer") {
        ChoiceRows(computers, computer, label = { it.machine.label }) { selected = it.machine.owner.env.value }
      }
    }
    item(key = "defaults:${machine.owner.env.value}", contentType = "defaults") {
      val initial = computer.defaults
      Block {
        when {
          !machine.online -> Txt("Reconnect this computer to change its settings.", Fast.type.body, Fast.colors.foregroundMuted)
          computer.error != null -> {
            Txt("Couldn’t update settings. Check the connection and your access, then try again.", Fast.type.body, Fast.colors.dangerForeground)
            FastButton("Reload settings", ButtonTone.Secondary, { store.refresh(machine.owner) })
          }
          initial == null -> Txt("Loading settings…", Fast.type.body, Fast.colors.foregroundMuted)
          !machine.settingsWrite -> Txt("You have read-only access to these settings.", Fast.type.body, Fast.colors.foregroundMuted)
        }
        if (initial != null && machine.online) {
          var draft by remember(initial) { mutableStateOf(initial) }
          val editable = computer.editable
          if (page == Setting.Threads) {
            SettingsCard(header = "Settle threads automatically") {
              SwitchRow("After a merge", draft.settleMerged, editable) { draft = draft.copy(settleMerged = it) }
              GroupedDivider()
              var days by remember(initial) { mutableIntStateOf(initial.inactiveDays ?: 7) }
              SwitchRow("After inactivity", draft.inactiveDays != null, editable) {
                draft = draft.copy(inactiveDays = if (it) days else null)
              }
              if (draft.inactiveDays != null) {
                GroupedDivider()
                DayStepper(days, editable) {
                  days = it
                  draft = draft.copy(inactiveDays = it)
                }
                GroupedDivider()
                SwitchRow("Keep open pull requests", draft.keepPullRequests, editable) { draft = draft.copy(keepPullRequests = it) }
              }
            }
          } else {
            SettingsCard(header = "Default workspace for new threads") {
              fun label(mode: WorkspaceMode?) = when (mode) {
                null -> "Automatic"
                WorkspaceMode.Local -> "Local checkout"
                WorkspaceMode.Worktree -> "New worktree"
              }
              if (editable) ChoiceRows(workspaceModes, draft.workspace, ::label) { draft = draft.copy(workspace = it) }
              else GroupedRow(label(draft.workspace))
            }
          }
          if (machine.settingsWrite) SheetButton(
            if (computer.busy) "Saving…" else "Save changes",
            { store.save(machine.owner, null, initial, draft) },
            enabled = editable && draft != initial,
          )
        }
      }
    }
  }
}

private val Minus = Glyph("M5 12h14")

@Composable
internal fun DayStepper(days: Int, enabled: Boolean, change: (Int) -> Unit) {
  var editing by rememberSaveable { mutableStateOf(false) }
  Column(
    Modifier.fillMaxWidth().padding(vertical = 12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Txt("Inactive days", Fast.type.bodyMedium, Fast.colors.foreground, Modifier.semantics { heading() })
    Row(Modifier.background(Fast.colors.secondary, CircleShape), verticalAlignment = Alignment.CenterVertically) {
      IconButton(Minus, "Decrease inactive days", { change(days - 1) }, enabled = enabled && days > 1)
      Pressable({ editing = true }, Modifier.sizeIn(minWidth = 76.dp, minHeight = 48.dp).clip(CircleShape), enabled, label = "Edit inactive days, $days") {
        Txt(if (days == 1) "1 day" else "$days days", Fast.type.bodyMedium, Fast.colors.foreground)
      }
      IconButton(Glyphs.Plus, "Increase inactive days", { change(days + 1) }, enabled = enabled && days < 90)
    }
  }
  if (editing && enabled) ActionSheet("Inactive days", { editing = false }) {
    val input = rememberTextFieldState(days.toString())
    val value = input.text.toString().toIntOrNull()?.takeIf { it in 1..90 }
    Field(input, "1–90", label = "Number of days", keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
    Txt("Enter a number from 1 to 90.", Fast.type.footnote, Fast.colors.foregroundMuted)
    SheetButton("Set days", { if (value != null) change(value); editing = false }, enabled = value != null)
  }
}
