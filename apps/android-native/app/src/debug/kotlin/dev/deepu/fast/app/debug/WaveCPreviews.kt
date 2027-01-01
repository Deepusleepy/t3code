package dev.deepu.fast.app.debug

import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.pair.Pairings
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.cloud.*
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.glass.GlassBackdropHost
import dev.deepu.fast.app.newthread.*
import dev.deepu.fast.app.picker.DraftPickerHost
import dev.deepu.fast.app.picker.UsageModes
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.cloud.CloudEnvironment
import dev.deepu.fast.core.projects.AdminMachine

@Composable
fun WaveCPreview(state: String, dark: Boolean, glass: Boolean) {
  val hosts = remember {
    listOf("MacBook Pro", "Studio PC").mapIndexed { index, name ->
      AdminMachine(Owner(EnvironmentId("preview-$index"), 1), name, true, true, true)
    }
  }
  var selected by remember { mutableStateOf(hosts.first()) }
  var quick by remember(state) { mutableStateOf(state == "quick_compose") }
  var full by remember(state) { mutableStateOf(state == "06_new_thread") }
  val field = rememberTextFieldState()
  val focus = remember { FocusRequester() }
  FastDesign.Theme(if (full) FastSurface.NewThread else FastSurface.Settings, dark) {
    GlassBackdropHost(glass, Modifier.background(Fast.colors.screen), backdrop = {
      if (state == "quick_compose" && !full) WaveAPreview("01_chats", dark, glass)
    }, chrome = {
      when {
        state == "pair" -> {
          val app = LocalContext.current.applicationContext as FastApp
          val scope = rememberCoroutineScope()
          PairScreen(remember { Pairings(app.core, scope) }, emptyList(), { null }, {}, {})
        }
        state == "07_add_project" -> ProjectSources(hosts, selected, {}, { selected = it }, {})
        state == "connect_signin" -> SettingsPage("T3 Connect", {}) {
          Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), Arrangement.spacedBy(20.dp)) {
            ConnectSignIn(true) {}
          }
        }
        state == "connect" -> SettingsPage("T3 Connect", {}, actions = { ToolbarButton(Glyphs.Refresh, "Refresh", {}) }) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            ConnectAccount("demo@example.org", true) {}
            SectionCard(header = "Computers") {
              hosts.forEachIndexed { index, host ->
                if (index > 0) SectionDivider()
                val link = CloudEnvironment(host.owner.env, host.label, checkNotNull(Origin.parse("https://example.org")), 0)
                MachineRow(Machine(link.id, host.label, link, false, if (index == 0) Availability.Online else Availability.Offline), true, { 0L }) {}
              }
            }
          }
        }
        else -> {
          val composer: @Composable () -> Unit = {
            if (full) CheckoutRow("Current checkout", "main", true) {}
            DraftCapsule(field, focus, true, full, "claudeAgent", UsageModes(false, false), "Opus", {}, {}, {},
              if (field.text.isBlank()) null else "Start", true, {})
          }
          if (full) FullDraft("mobile-app", selected.label, true, true, {}, {}, composer)
          else if (quick) DraftPickerHost(quick = true) {
            QuickComposeSheet("mobile-app", true, {}, { full = true }, { quick = false }, composer)
          }
        }
      }
    })
  }
}
