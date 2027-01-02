package dev.deepu.fast.app.settings

import dev.deepu.fast.app.theme.Personalization
import dev.deepu.fast.app.theme.ChatOption
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.core.present.FollowUp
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
  if (page == Setting.Chat) {
    val prefs = DevicePreferences.get(LocalContext.current).appearance.personalization
    val options by prefs.state.collectAsStateWithLifecycle()
    val delivery by core.followUp.collectAsStateWithLifecycle()
    SettingsPage(page.title, null, back) { chatOptions(options, prefs::update, delivery, core::followUp) }
    return
  }
  val scope = rememberCoroutineScope()
  val store = remember(core) { core.projectAdmin(scope) }
  val computers = store.visit(AdminPage.Projects).hosts
  val facts by core.facts.collectAsStateWithLifecycle()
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
      val initial = computer.defaults ?: facts[machine.owner.env]?.workspaceDefaults
      Block {
        when {
          machine.owner.env in LocalConnectingHosts.current -> Txt("Connecting…", Fast.type.body, Fast.colors.foregroundMuted)
          !machine.online -> Txt("Reconnect this computer to change its settings.", Fast.type.body, Fast.colors.foregroundMuted)
          computer.error != null -> {
            Txt("Couldn’t update settings. Check the connection and your access, then try again.", Fast.type.body, Fast.colors.dangerForeground)
            FastButton("Reload settings", ButtonTone.Secondary, { store.refresh(machine.owner) })
          }
          !machine.settingsWrite -> Txt("You have read-only access to these settings.", Fast.type.body, Fast.colors.foregroundMuted)
        }
        if (initial != null && machine.online) {
          var draft by remember(initial) { mutableStateOf(initial) }
          val editable = computer.editable
          if (page != Setting.Worktrees) {
            SettingsCard(header = "Settle threads automatically") {
              SwitchRow("After a merge", draft.settleMerged, editable) { draft = draft.copy(settleMerged = it) }
              SettingDivider()
              var days by remember(initial) { mutableIntStateOf(initial.inactiveDays ?: 14) }
              SwitchRow("After inactivity", draft.inactiveDays != null, editable) {
                draft = draft.copy(inactiveDays = if (it) days else null)
              }
              if (draft.inactiveDays != null) {
                SettingDivider()
                DayStepper(days, editable) {
                  days = it
                  draft = draft.copy(inactiveDays = it)
                }
                SettingDivider()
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
              else SettingRow(label(draft.workspace))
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
        Txt(days.toString(), Fast.type.bodyMedium, Fast.colors.foreground)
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

internal fun LazyListScope.chatOptions(
  state: Personalization,
  update: ((Personalization) -> Personalization) -> Unit,
  delivery: FollowUp,
  changeDelivery: (FollowUp) -> Unit,
) {
  val inset = Modifier.padding(horizontal = 16.dp).padding(bottom = 20.dp)
  item("delivery", "choice") {
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsCard(inset, "While the agent is running", "Hold Send to choose how to deliver one follow-up.") {
      SettingRow("Your messages", value = delivery.name, onClick = { choosing = true })
    }
    if (choosing) ActionSheet("Your messages", { choosing = false }) {
      SettingsGroupCard {
        ChoiceRows(FollowUp.entries, delivery, label = { it.name }, detail = {
          when (it) {
            FollowUp.Steer -> "Send now to guide the current turn."
            FollowUp.Queue -> "Send when the current turn ends."
          }
        }) {
          changeDelivery(it)
          choosing = false
        }
      }
    }
  }
  for (option in ChatOption.entries) item(option, "toggle") {
    SettingsCard(inset, option.group) {
      SwitchRow(option.label, option in state.chat, subtitle = option.detail) { enabled ->
        update { it.copy(chat = if (enabled) it.chat + option else it.chat - option) }
      }
    }
  }
}
