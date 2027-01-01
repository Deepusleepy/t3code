package dev.deepu.fast.app.settings

import dev.deepu.fast.app.peers.PeerLinksSheet
import dev.deepu.fast.core.peers.peerLinksStore
import dev.deepu.fast.app.prompt.PromptSuggestionsSettingRow
import dev.deepu.fast.core.prompt.PromptSuggestionSource
import dev.deepu.fast.core.prompt.PromptSuggestionsState
import dev.deepu.fast.core.prompt.promptSuggestions
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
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
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.ForgetResult
import dev.deepu.fast.core.runtime.HostHandle
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.HostRoute
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.RouteEdit
import dev.deepu.fast.core.runtime.RouteState
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.launch

@Composable
fun HostScreen(core: T3Core, environment: EnvironmentId, onBack: () -> Unit, onPair: (address: String) -> Unit, onForgotten: () -> Unit, promptSource: PromptSuggestionSource? = null) {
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
  val status = HostWords.status(model, host)
  var peers by rememberSaveable(environment) { mutableStateOf(false) }
  if (peers) {
    val store = remember(core, environment) { core.peerLinksStore(scope, environment) }
    PeerLinksSheet(store) { peers = false }
  }
  SettingsPage(model.label, status.text, onBack) {
    item(key = "status", contentType = "status") { StatusBlock(model, status, handle, onPair = { onPair(model.origin) }) }
    section("Name")
    item(key = "name", contentType = "name") { NameBlock(core, model) }
    item(key = "home", contentType = "home") {
      val enabled = prefs.allows(environment)
      SettingsGroupCard(footer = HostWords.HIDDEN) {
        SettingRow(HostWords.HOME, subtitle = HostWords.visibility(enabled), trailing = {
          FastSwitch(enabled, { prefs.enable(environment, it, environments) }, Modifier.semantics { contentDescription = HostWords.HOME }, enabled = prefs.loaded)
        })
      }
    }
    item(key = "prompts", contentType = "prompts") {
      val source = promptSource ?: remember(core, environment) { core.promptSuggestions(scope, environment) }
      val setting by source.setting.collectAsStateWithLifecycle(PromptSuggestionsState.Loading)
      SettingsGroupCard { PromptSuggestionsSettingRow(setting, { enabled -> scope.launch { source.update(enabled) } }) }
    }
    item(key = "peers") {
      SettingsGroupCard { SettingRow("Linked computers", onClick = { peers = true }) }
    }
    section("Addresses")
    if (handle == null || host == null) {
      item(key = "no-routes", contentType = "no-routes") { Block { Txt(model.origin, Fast.type.footnoteMono, Fast.colors.foreground) } }
    } else {
      items(host.routes.size, key = { "route:${host.routes[it].origin}" }, contentType = { "route" }) { index ->
        RouteRow(host.routes[index], host, handle)
      }
      item(key = "add-route", contentType = "add-route") { AddRouteBlock(host, facts, handle) }
    }
    section("About this computer")
    item(key = "about", contentType = "about") { AboutBlock(model, facts) }
    item(key = "forget", contentType = "forget") {
      Block(Modifier.padding(top = Fast.space.unit * 4)) {
        Txt(
          "Forget removes this computer, its cached threads, its images and its unsent messages from this phone. A new thread you have not started yet keeps its text and photos and waits until you pick another computer. The computer keeps its threads.",
          Fast.type.footnote,
          Fast.colors.foregroundMuted,
        )
        ConfirmButton(
          if (forgetting) "Forgetting…" else "Forget this computer",
          "Tap again to forget",
          enabled = !forgetting,
          modifier = Modifier.fillMaxWidth(),
          onConfirm = forget,
        )
        if (result == ForgetResult.Failed) Txt("This computer could not be removed, so it is still paired. Try again.", Fast.type.footnote, Fast.colors.dangerForeground)
      }
    }
  }
}

@Composable
private fun StatusBlock(model: EnvironmentModel, status: HostStatus, handle: HostHandle?, onPair: () -> Unit) {
  val theme = Fast.theme
  Block {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      ToneDot(status.tone)
      Txt(status.text, theme.type.bodyMedium, theme.colors.foreground)
    }
    Txt(HostWords.session(model.session), theme.type.footnote, theme.colors.foregroundMuted)
    when (model.link) {
      LinkStatus.NeedsPairing -> FastButton("Pair again", ButtonTone.Primary, onClick = onPair, modifier = Modifier.fillMaxWidth())
      LinkStatus.Online, LinkStatus.Connecting -> Unit
      LinkStatus.Offline, LinkStatus.Failed ->
        if (handle != null) FastButton("Try now", ButtonTone.Secondary, onClick = handle::reconnect, modifier = Modifier.fillMaxWidth())
    }
  }
}

@Composable
private fun NameBlock(core: T3Core, model: EnvironmentModel) {
  val theme = Fast.theme
  val nickname = model.label.takeIf { it != model.hostLabel }
  val field = rememberTextFieldState(nickname.orEmpty())
  Block {
    Txt("A name for this computer on this phone only. The computer keeps its own name.", theme.type.footnote, theme.colors.foregroundMuted)
    Field(field, model.hostLabel)
    Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
      val typed = field.text.toString().trim()
      FastButton("Save name", ButtonTone.Primary, enabled = typed.isNotEmpty() && typed != nickname, onClick = { core.rename(model.id, typed) })
      if (nickname != null) {
        FastButton(
          "Use computer's name",
          ButtonTone.Secondary,
          onClick = {
            field.clearText()
            core.rename(model.id, null)
          },
        )
      }
    }
  }
}

@Composable
private fun RouteRow(route: HostRoute, host: HostModel, handle: HostHandle) {
  val theme = Fast.theme
  val parts = listOfNotNull(HostWords.kind(route.kind), HostWords.state(route.state), "paired address".takeIf { route.paired })
  val tone =
    when (route.state) {
      RouteState.Active -> HostTone.Good
      RouteState.Standby -> HostTone.Busy
      RouteState.Unreachable -> HostTone.Warn
      RouteState.WrongHost, RouteState.Blocked -> HostTone.Bad
    }
  Row(
    Modifier.fillMaxWidth().padding(horizontal = theme.space.gutter, vertical = theme.space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
  ) {
    ToneDot(tone)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
      Txt(route.origin, theme.type.footnoteMono, theme.colors.foreground, maxLines = 2)
      Txt(parts.joinToString(" · "), theme.type.label, theme.colors.foregroundMuted, maxLines = 2)
    }
    if (host.routes.size > 1) {
      FastButton("Remove", ButtonTone.Secondary, enabled = host.edit != RouteEdit.Checking, onClick = { handle.removeRoute(route.origin) })
    }
  }
}

@Composable
private fun AddRouteBlock(host: HostModel, facts: HostFacts?, handle: HostHandle) {
  val theme = Fast.theme
  val field = rememberTextFieldState()
  var asked by rememberSaveable { mutableStateOf(false) }
  val checking = host.edit == RouteEdit.Checking
  LaunchedEffect(host.edit, asked) { if (asked && host.edit == RouteEdit.Added) field.clearText() }
  Block {
    Txt(
      "Add another address for this computer, such as its Tailscale name or a tunnel. The app uses the last one that worked and tries the others in order.",
      theme.type.footnote,
      theme.colors.foregroundMuted,
    )
    Field(field, "http://studio.tailnet.ts.net:3773", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
    FastButton(
      if (checking) "Checking…" else "Add address",
      ButtonTone.Secondary,
      enabled = !checking && field.text.isNotBlank(),
      modifier = Modifier.fillMaxWidth(),
      onClick = {
        asked = true
        handle.addRoute(field.text.toString())
      },
    )
    val message = if (asked) HostWords.edit(host.edit) else null
    if (message != null) Txt(message, theme.type.footnote, if (HostWords.editFailed(host.edit)) theme.colors.dangerForeground else theme.colors.foregroundMuted)
    val suggestions = remember(host, facts?.routes) { facts?.let { host.suggestions(it.routes) }.orEmpty() }
    if (suggestions.isNotEmpty()) {
      Txt("The computer also says it answers at", theme.type.labelMedium, theme.colors.foregroundTertiary)
      for (hint in suggestions) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
            Txt(hint.url, theme.type.footnoteMono, theme.colors.foreground, maxLines = 2)
            Txt(HostWords.kind(hint.kind), theme.type.label, theme.colors.foregroundMuted, maxLines = 1)
          }
          FastButton(
            "Add",
            ButtonTone.Secondary,
            enabled = !checking,
            onClick = {
              asked = true
              handle.addRoute(hint.url)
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
    Fact("Computer ID", model.id.value)
  }
}

@Composable
private fun Fact(name: String, value: String) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit / 2)) {
    Txt(name, theme.type.label, theme.colors.foregroundTertiary, maxLines = 1)
    Txt(value, theme.type.footnote, theme.colors.foreground)
  }
}
