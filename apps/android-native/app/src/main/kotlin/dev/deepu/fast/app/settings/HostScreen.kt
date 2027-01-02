package dev.deepu.fast.app.settings

import dev.deepu.fast.app.ui.displayConnection
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.produceState
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.details.DetailsWords
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.peers.peerLinksStore
import dev.deepu.fast.app.prompt.PromptSuggestionsSettingRow
import dev.deepu.fast.core.prompt.PromptSuggestionSource
import dev.deepu.fast.core.prompt.PromptSuggestionsState
import dev.deepu.fast.core.prompt.promptSuggestions
import androidx.compose.foundation.background
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.ui.FastSwitch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.settings.SettingsHeader
import dev.deepu.fast.app.settings.settingsCanvas
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.ForgetResult
import dev.deepu.fast.core.runtime.HostHandle
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.RouteEdit
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.launch

@Composable
fun HostScreen(core: T3Core, environment: EnvironmentId, onBack: () -> Unit, onPair: (address: String) -> Unit, onForgotten: () -> Unit, promptSource: PromptSuggestionSource? = null, onPeers: (() -> Unit)? = null) {
  val prefs = rememberHomePrefs()
  val environments by core.environments.collectAsStateWithLifecycle()
  val allFacts by core.facts.collectAsStateWithLifecycle()
  val scope = rememberCoroutineScope()
  var forgetting by remember { mutableStateOf(false) }
  var result by rememberSaveable { mutableStateOf<ForgetResult?>(null) }
  val forget: () -> Unit = {
    forgetting = true
    result = null
    scope.launch {
      result = core.forget(environment)
      forgetting = false
      if (result == ForgetResult.Forgotten) {
        prefs.enable(environment, true, environments)
        onForgotten()
      }
    }
  }
  val finish: () -> Unit = {
    forgetting = true
    scope.launch {
      if (core.finishForgetting()) result = ForgetResult.Forgotten
      forgetting = false
      if (result == ForgetResult.Forgotten) {
        prefs.enable(environment, true, environments)
        onForgotten()
      }
    }
  }
  val model = environments.firstOrNull { it.id == environment }
  if (model == null) {
    Column(Modifier.fillMaxSize().background(settingsCanvas)) {
      SettingsHeader(title = "Computer", subtitle = null, onBack = onBack)
      Box(Modifier.weight(1f).fillMaxWidth()) {
        if (forgetting) {
          EmptyState("Removing computer", "Deleting what it left on this phone.", Modifier.align(Alignment.Center))
        } else if (result == ForgetResult.Unfinished) {
          EmptyState("Computer removed", "Some of its data on this phone could not be deleted yet. The app tries again at its next start.", Modifier.align(Alignment.Center)) {
            FastButton("Try again now", ButtonTone.Primary, onClick = finish)
          }
        } else {
          EmptyState("Computer removed", "This computer is no longer paired with this phone.", Modifier.align(Alignment.Center))
        }
      }
    }
    return
  }
  val handle = core.host(environment)
  val host = handle?.model?.collectAsStateWithLifecycle()?.value
  val facts = allFacts[environment]
  val status = HostWords.status(model.displayConnection(), host)
  var peers by rememberSaveable(environment) { mutableStateOf(false) }
  if (peers) {
    val store = remember(core, environment) { core.peerLinksStore(scope, environment) }
    LinkedComputers(store) { peers = false }
    return
  }
  val initial = remember(core, environment, model.link, facts?.confirmedSession) {
    val tools = core.tools(environment)
    try {
      tools.cachedResources()?.let(DetailsWords::load).orEmpty()
    } finally {
      tools.close()
    }
  }
  val resources by androidx.compose.runtime.key(core, environment, model.link, facts?.confirmedSession) {
    produceState(initial) {
      if (model.link != LinkStatus.Online) return@produceState
      val tools = core.tools(environment)
      try {
        (tools.resources() as? ToolResult.Ok)?.value?.let { value = DetailsWords.load(it) }
      } finally {
        tools.close()
      }
    }
  }
  val source = promptSource ?: remember(core, environment) { core.promptSuggestions(scope, environment) }
  val liveSetting by source.setting.collectAsStateWithLifecycle(PromptSuggestionsState.Loading)
  val setting = if (liveSetting == PromptSuggestionsState.Loading && promptSource == null)
    facts?.promptSuggestionsEnabled?.let { PromptSuggestionsState.ReadOnly(it) } ?: liveSetting else liveSetting
  var removing by rememberSaveable(environment) { mutableStateOf(false) }
  var adding by rememberSaveable(environment) { mutableStateOf(false) }
  var address by remember(environment) { mutableStateOf<String?>(null) }
  if (removing) DetailSheet("Remove computer?", { removing = false }) {
    Block {
      Txt("This removes cached threads, images and unsent messages from this phone. Threads on the computer and new drafts are kept.",
        Fast.type.body, Fast.colors.foreground)
      FastButton("Confirm removal", ButtonTone.Danger, { removing = false; forget() }, Modifier.fillMaxWidth(), !forgetting)
    }
  }
  val connectOnly = host != null && host.routes.isNotEmpty() &&
    core.connectRoutes().none { it.id == environment && it.source == Provenance.Direct }
  if (adding && host != null) DetailSheet("Add address", { adding = false }) {
    AddRouteBlock(host, facts, handle, if (!connectOnly) null else { address ->
      adding = false
      onPair(address)
    })
  }
  address?.let { origin ->
    DetailSheet("Connection address", { address = null }) {
      Block(Modifier.verticalScroll(rememberScrollState())) {
        androidx.compose.foundation.text.selection.SelectionContainer {
          Txt(origin, Fast.type.footnoteMono, Fast.colors.foreground)
        }
        if (handle != null && host != null && host.routes.size > 1) {
          ConfirmButton("Remove address", "Confirm removal", {
            handle.removeRoute(origin)
            address = null
          }, Modifier.fillMaxWidth(), host.edit != RouteEdit.Checking)
        }
      }
    }
  }
  SettingsPage(model.label, status.text, onBack) {
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    item("status") {
      ResourceCard(inset, model, status, resources) {
        if (model.link == LinkStatus.NeedsPairing || model.session is dev.deepu.fast.core.runtime.SessionModel.SignedOut) {
          SettingDivider()
          SettingRow("Pair again", onClick = { onPair(if (connectOnly) "" else model.origin) })
        } else if (handle != null && status.tone != HostTone.Busy && (model.link == LinkStatus.Offline || model.link == LinkStatus.Failed)) {
          SettingDivider()
          SettingRow("Reconnect", onClick = handle::reconnect)
        }
      }
    }
    item("name") {
      NameBlock(model, inset) { core.rename(model.id, it) }
    }
    item("preferences") {
      val enabled = prefs.allows(environment)
      SettingsCard(inset, "Preferences", if (enabled) null else HostWords.HIDDEN) {
        SettingRow(HostWords.HOME, subtitle = HostWords.visibility(enabled), trailing = {
          FastSwitch(enabled, { prefs.enable(environment, it, environments) },
            Modifier.semantics { contentDescription = HostWords.HOME }, enabled = prefs.loaded)
        })
        SettingDivider()
        PromptSuggestionsSettingRow(setting, { enabled -> scope.launch { source.update(enabled) } })
      }
    }
    item("connections") {
      SettingsCard(inset, "Connections & linked computers") {
        SettingRow("Linked computers", onClick = onPeers ?: { peers = true })
        if (host == null || host.routes.isEmpty()) {
          SettingDivider()
          SettingRow("Paired address", onClick = { address = model.origin })
        } else {
          for (route in host.routes) {
            SettingDivider()
            val kind = if (route.kind == dev.deepu.fast.core.runtime.RouteKind.Tunnel &&
              android.net.Uri.parse(route.origin).host?.endsWith(".t3coderelay.com", true) == true)
              "T3 Connect tunnel" else HostWords.kind(route.kind)
            SettingRow("$kind · ${HostWords.state(route.state)}", onClick = { address = route.origin })
          }
          SettingDivider()
          SettingRow("Add address", onClick = { adding = true })
        }
        if (host != null && HostWords.editFailed(host.edit) && !adding)
          Txt(HostWords.edit(host.edit).orEmpty(), Fast.type.footnote, Fast.colors.dangerForeground, Modifier.padding(14.dp))
      }
    }
    item("about") {
      var expanded by rememberSaveable { mutableStateOf(false) }
      SettingsCard(inset, null) {
        SettingRow("About this computer", onClick = { expanded = !expanded })
        if (expanded) AboutBlock(model, facts)
      }
    }
    item("remove") {
      SettingsCard(inset, null) {
        Pressable({ removing = true }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = !forgetting) {
          Txt(if (forgetting) "Removing…" else "Remove computer", Fast.type.bodyMedium, Fast.colors.dangerForeground)
        }
        if (result == ForgetResult.Failed) Txt("This computer could not be removed, so it is still paired. Try again.",
          Fast.type.footnote, Fast.colors.dangerForeground, Modifier.padding(14.dp))
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun ResourceCard(
  inset: Modifier, model: EnvironmentModel, status: HostStatus, resources: List<String>, actions: @Composable () -> Unit,
) {
  SettingsCard(inset, "Status & resources", HostWords.session(model.session)) {
    val (label, color) = when (status.tone) {
      HostTone.Good -> "Online" to Fast.colors.statusEmerald
      HostTone.Busy -> "Connecting" to Fast.colors.foregroundMuted
      HostTone.Warn -> "Offline" to Fast.colors.warningForeground
      HostTone.Bad -> (if (model.session is dev.deepu.fast.core.runtime.SessionModel.SignedOut) "Signed out"
        else if (model.link == LinkStatus.NeedsPairing) "Pair again" else "Unavailable") to Fast.colors.dangerForeground
    }
    SettingRow("Connection", trailing = {
      Txt(label,
        Fast.type.labelMedium, color, Modifier.background(color.copy(alpha = .12f), CircleShape).padding(10.dp, 5.dp))
    })
    for (line in resources) {
      val label = line.substringBefore(" · ")
      if (label == "CPU" || label == "RAM") {
        SettingDivider()
        SettingRow(label, value = line.substringAfter(" · "))
      }
    }
    actions()
  }
}

@Composable
internal fun NameBlock(model: EnvironmentModel, inset: Modifier, rename: (String?) -> Unit) {
  SettingsCard(inset, "Display name") {
    val nickname = model.label.takeIf { it != model.hostLabel }
    val field = rememberTextFieldState(nickname.orEmpty())
    val typed = field.text.toString().trim()
    val changed = typed.isNotEmpty() && typed != nickname && typed != model.hostLabel
    val save = { if (changed) rename(typed) }
    Row(Modifier.fillMaxWidth().padding(10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
      Field(field, model.hostLabel, Modifier.weight(1f), label = "Display name", onKeyboardAction = save)
      Pressable(save, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), enabled = changed) {
        Txt("Save", Fast.type.bodyMedium, if (changed) Fast.colors.primaryText else Fast.colors.foregroundMuted)
      }
    }
    if (nickname != null) {
      SettingDivider()
      SettingRow("Use computer's name", subtitle = model.hostLabel, onClick = {
        field.clearText()
        rename(null)
      })
    }
  }
}

@Composable
private fun AddRouteBlock(host: HostModel, facts: HostFacts?, handle: HostHandle, pair: ((String) -> Unit)?) {
  val theme = Fast.theme
  val field = rememberTextFieldState()
  var asked by rememberSaveable { mutableStateOf(false) }
  val checking = host.edit == RouteEdit.Checking
  LaunchedEffect(host.edit, asked) { if (asked && host.edit == RouteEdit.Added) field.clearText() }
  Block(Modifier.verticalScroll(rememberScrollState())) {
    Txt(
      if (pair != null) "Pair directly with a code from this computer to use a local or Tailscale address."
      else "Add another address for this computer, such as its Tailscale name or a tunnel. The app uses the last one that worked and tries the others in order.",
      theme.type.footnote,
      theme.colors.foregroundMuted,
    )
    Field(field, "http://studio.tailnet.ts.net:3773", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
    FastButton(
      if (checking) "Checking…" else if (pair != null) "Pair directly" else "Add address",
      ButtonTone.Secondary,
      enabled = !checking && field.text.isNotBlank(),
      modifier = Modifier.fillMaxWidth(),
      onClick = {
        asked = true
        if (pair != null) pair(field.text.toString().trim()) else handle.addRoute(field.text.toString())
      },
    )
    val message = if (asked) HostWords.edit(host.edit) else null
    if (message != null) Txt(message, theme.type.footnote, if (HostWords.editFailed(host.edit)) theme.colors.dangerForeground else theme.colors.foregroundMuted)
    val suggestions = remember(host, facts?.routes, pair != null) { facts?.let { (if (pair == null) host else host.copy(routes = host.routes.map { it.copy(paired = false) })).suggestions(it.routes) }.orEmpty() }
    if (suggestions.isNotEmpty()) {
      Txt("The computer also says it answers at", theme.type.labelMedium, theme.colors.foregroundTertiary)
      for (hint in suggestions) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
            Txt(hint.url, theme.type.footnoteMono, theme.colors.foreground, maxLines = 2)
            Txt(HostWords.kind(hint.kind), theme.type.label, theme.colors.foregroundMuted, maxLines = 1)
          }
          FastButton(
            if (pair != null) "Pair" else "Add",
            ButtonTone.Secondary,
            enabled = !checking,
            onClick = {
              asked = true
              if (pair != null) pair(hint.url) else handle.addRoute(hint.url)
            },
          )
        }
      }
    }
  }
}

@Composable
private fun AboutBlock(model: EnvironmentModel, facts: HostFacts?) {
  val theme = Fast.theme
  val muted = theme.colors.foregroundMuted
  Block {
    if (facts == null) {
      Txt("Details appear after the first connection.", theme.type.footnote, muted)
    } else {
      if (!facts.live) Txt("From the last connection", theme.type.labelMedium, theme.colors.foregroundTertiary)
      Fact("Server version", facts.serverVersion)
      Fact("Calls itself", facts.label ?: model.hostLabel)
      val providers = facts.providers.joinToString("\n") { provider ->
        if (provider.usable) "${provider.label}: ${provider.models.size} ${if (provider.models.size == 1) "model" else "models"}" else "${provider.label}: ${provider.unavailableReason ?: "not available"}"
      }
      if (providers.isNotEmpty()) Fact("Providers", providers)
      Fact("Projects", facts.projects.size.toString())
    }
    var showId by remember { mutableStateOf(false) }
    if (showId) Fact("Computer ID", model.id.value)
    else SettingRow("Show computer ID", onClick = { showId = true })
  }
}

@Composable
@NonRestartableComposable
private fun Fact(name: String, value: String) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit / 2)) {
    Txt(name, theme.type.label, theme.colors.foregroundTertiary, maxLines = 1)
    Txt(value, theme.type.footnote, theme.colors.foreground)
  }
}
