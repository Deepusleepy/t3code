package dev.deepu.fast.app.projects

import dev.deepu.fast.app.ui.LocalConnectingHosts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.projects.*
import java.text.DateFormat
import java.util.Date

private data class Disconnect(val owner: Owner, val forge: ForgeIntegration, val token: Boolean)

@Composable
fun SourceControlScreen(store: ProjectAdminStore, onBack: () -> Unit) {
  val state = store.visit(AdminPage.SourceControl)
  var defaults by remember(store) { mutableStateOf<Owner?>(null) }
  var disconnect by remember(store) { mutableStateOf<Disconnect?>(null) }
  AdminList("Source control", state, store, onBack) {
    items(state.hosts, key = { it.machine.owner.env.value }, contentType = { "machine" }) { host ->
      val owner = host.machine.owner
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Txt(host.machine.label, Fast.type.headlineBold, Fast.colors.foreground)
        val status = when {
          owner.env in LocalConnectingHosts.current -> "Connecting…"
          !host.machine.online -> "Offline"
          host.error != null -> host.error
          host.busy && host.prompt == null -> "Updating…"
          !host.machine.settingsWrite -> "Read only"
          host.integrations.isEmpty() -> "No integrations found"
          else -> null
        }
        if (status != null) Txt(status, Fast.type.footnote, Fast.colors.foregroundMuted)
        SectionCard {
          SectionRow("Workspace defaults", subtitle = "Models, permissions and auto-settle",
            leading = { Icon(Glyphs.Settings, Fast.colors.primaryText, 20.dp) },
            onClick = if (host.editable) ({ defaults = owner }) else null)
          for (forge in host.integrations) {
            SectionDivider()
            val action = when {
              !host.editable -> null
              forge.hasToken -> "Disconnect token"
              forge.signedIn -> "Disconnect"
              forge.canSignIn -> "Sign in"
              else -> null
            }
            val detail = listOf(forge.key.host, forge.status).filter { it.isNotBlank() }.joinToString(" · ")
            SectionRow(forge.label, subtitle = detail, value = action, onClick = if (action == null) null else ({
              if (forge.signedIn || forge.hasToken) disconnect = Disconnect(owner, forge, forge.hasToken)
              else store.signIn(owner, forge.key)
            }))
          }
        }
        host.prompt?.let { DeviceSignIn(it) { store.cancelSignIn(owner) } }
      }
    }
  }

  state.hosts.find { it.machine.owner == defaults }?.let { host ->
    WorkspaceDefaultsSheet(host, null, { defaults = null }) { before, after ->
      store.save(host.machine.owner, null, before, after)
      defaults = null
    }
  }
  val request = disconnect ?: return
  val host = state.hosts.find { it.machine.owner == request.owner } ?: return
  ActionSheet(if (request.token) "Disconnect token?" else "Disconnect account?", { disconnect = null }) {
    Txt(host.machine.label + " · " + request.forge.key.host, Fast.type.bodyBold, Fast.colors.foreground)
    Txt("This clears the saved credential on this machine. Other machines and CLI logins stay connected.",
      Fast.type.body, Fast.colors.foreground)
    SheetButton("Confirm disconnect", {
      store.disconnect(request.owner, request.forge.key, request.token)
      disconnect = null
    }, ButtonTone.Danger, host.editable)
  }
}

@Composable
private fun DeviceSignIn(prompt: DevicePrompt, cancel: () -> Unit) {
  val context = LocalContext.current
  val browser = LocalUriHandler.current
  val expiry = remember(prompt) { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(prompt.expiresAt)) }
  var failed by remember(prompt) { mutableStateOf(false) }
  SectionCard {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt("Paste the device code in your browser by $expiry", Fast.type.bodyMedium, Fast.colors.foreground)
      Txt(dev.deepu.fast.core.admin.publicAddress(prompt.verificationUri), Fast.type.footnote, Fast.colors.foregroundMuted)
      SheetButton("Copy code and open browser", {
        copyToClipboard(context, prompt.code, sensitive = true)
        failed = runCatching { browser.openUri(prompt.verificationUri) }.isFailure
      })
      if (failed) {
        Txt("Open the address above in a browser.", Fast.type.footnote, Fast.colors.foreground)
        SheetButton("Copy sign-in link", { copyToClipboard(context, prompt.verificationUri, sensitive = true) }, ButtonTone.Secondary)
      }
      SheetButton("Cancel sign-in", cancel, ButtonTone.Secondary)
    }
  }
}
