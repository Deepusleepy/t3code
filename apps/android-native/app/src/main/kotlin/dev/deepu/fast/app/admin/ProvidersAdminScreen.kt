package dev.deepu.fast.app.admin

import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.settings.SettingsGroupCard
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.app.usage.providerName
import dev.deepu.fast.core.admin.*

private val emailPattern = Regex("""([^\s<>,;@]+)@([^\s<>,;@]+)""")

internal fun String.maskEmails() = emailPattern.replace(this) { match ->
  "${match.groupValues[1].first()}***@${match.groupValues[2]}"
}

@Composable
internal fun AccountIdentity(identity: String) {
  val masked = remember(identity) { identity.maskEmails() }
  Txt(masked, Fast.type.footnote, Fast.colors.foregroundMuted)
}

private class Confirmation(val row: AdminRow, val provider: AdminProvider, val remove: Boolean)

@Composable
fun ProvidersAdminScreen(store: AdminStore, modifier: Modifier = Modifier, onBack: (() -> Unit)? = null) {
  val rows = adminRows(store, AdminPage.Providers)
  var claudeHost by remember(store) { mutableStateOf<AdminHost?>(null) }
  var confirm by remember { mutableStateOf<Confirmation?>(null) }
  AdminList("Providers", rows, store, modifier, onBack) { visible ->
    val accounts = providerAccounts(visible)
    if (visible.isNotEmpty() && accounts.isEmpty() && visible.all { it.problem == null && !it.busy }) {
      item("providers-empty", contentType = "empty") { EmptyState("No providers", "No provider instances found on these computers.") }
    }
    items(accounts.entries.toList(), key = { "${it.key.driver}\u0000${it.key.identity}\u0000${it.key.workspace.orEmpty()}" }, contentType = { "account" }) { (_, hosts) ->
      val first = hosts.first().provider
      SettingsGroupCard {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          Box(Modifier.size(40.dp).background(Fast.colors.foreground.copy(alpha = .06f), CircleShape),
            contentAlignment = Alignment.Center) {
            ProviderMark(first.driver, size = 24.dp)
          }
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Txt(if (first.name == first.driver) providerName(first.driver) else first.name.maskEmails(), Fast.type.bodyBold, Fast.colors.foreground)
            val identity = listOfNotNull(first.email ?: first.accountLabel, first.workspace).joinToString(" · ")
            if (identity.isNotEmpty()) AccountIdentity(identity)
          }
        }
        for ((row, provider) in hosts) {
          SettingDivider()
          ProviderInstance(row, provider, store, { claudeHost = row.host }) { confirm = Confirmation(row, provider, it) }
        }
      }
    }
  }
  val selected = claudeHost
  if (selected != null) {
    val row = rows.find { it.host == selected && it.host.canManage }
    if (row != null) ClaudeAccountsSheet(row, store) { claudeHost = null }
    else LaunchedEffect(selected) { claudeHost = null }
  }
  val prompt = confirm
  if (prompt != null && rows.any { it === prompt.row }) {
    val provider = prompt.provider
    val reset = prompt.remove && provider.isDefault
    ConfirmChange(when {
      reset -> "Reset"
      prompt.remove -> "Remove"
      else -> "Disable"
    }, provider.name.maskEmails(), prompt.row.host.label.maskEmails(), when {
      reset -> "This restores the default provider settings."
      prompt.remove -> "This deletes the instance settings. The runtime stays installed."
      else -> "This instance won’t be available for new sessions until you enable it again."
    }, { confirm = null }) {
      if (prompt.remove) store.remove(prompt.row, provider) else store.setEnabled(prompt.row, provider, false)
    }
  }
  val signingIn = rows.firstOrNull { it.setup is Setup.Auth }
  if (signingIn != null) SignInSheet(signingIn, signingIn.setup as Setup.Auth, store)
}

@Composable
@NonRestartableComposable
private fun ProviderInstance(row: AdminRow, provider: AdminProvider, store: AdminStore, accounts: () -> Unit, confirm: (Boolean) -> Unit) {
  val active = row.setup?.takeIf { it.instanceId == provider.id }
  val available = row.writable && row.setup == null
  val status = when {
    active != null -> active.phase
    provider.updating -> "updating"
    !provider.enabled -> "disabled"
    !provider.installed -> "not installed"
    provider.status == "ready" && provider.auth == "unauthenticated" -> "signed out"
    else -> provider.status
  }
  val colors = Fast.colors
  Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(row.host.label.maskEmails(), Fast.type.bodyMedium, colors.foreground, Modifier.weight(1f), maxLines = 2)
      val tone = when (status) {
        "error", "failed" -> colors.dangerForeground
        "disabled", "not installed" -> colors.foregroundMuted
        "ready" -> colors.statusEmerald
        "signed out" -> colors.warningForeground
        else -> colors.primaryText
      }
      Txt(status.replaceFirstChar { it.uppercase() }, Fast.type.captionMedium, tone,
        Modifier.widthIn(max = 132.dp).background(tone.copy(alpha = .12f), CircleShape)
          .padding(horizontal = 10.dp, vertical = 5.dp), maxLines = 2)
      if (row.host.canManage && (provider.enabled || provider.configured)) {
        var menu by remember(row.host.owner, provider.id) { mutableStateOf(false) }
        Box {
          IconButton(Glyphs.Dots, "Manage " + provider.name.maskEmails() + " on " + row.host.label.maskEmails(),
            { menu = true }, enabled = available)
          FastMenu(menu, { menu = false }) {
            if (provider.enabled) FastMenuItem("Disable", enabled = available) {
              menu = false
              confirm(false)
            }
            if (provider.configured) FastMenuItem(if (provider.isDefault) "Reset" else "Remove", enabled = available) {
              menu = false
              confirm(true)
            }
          }
        }
      }
    }
    val auth = when (provider.auth) {
      "authenticated" -> "Signed in"
      "unauthenticated" -> "Signed out"
      else -> "Sign-in unknown"
    }
    val instance = provider.id.takeUnless { provider.isDefault || it == provider.name }
    val version = if (provider.installed && provider.canUpdate && provider.latest != null)
      listOfNotNull(provider.version, provider.latest).joinToString(" → ") else provider.version
    val details = listOfNotNull(instance, version, auth.takeIf { provider.installed && provider.enabled && status != "signed out" })
    if (details.isNotEmpty()) Txt(details.joinToString(" · ").maskEmails(), Fast.type.footnote, colors.foregroundMuted)
    when (row.updateResult?.takeIf { it.instanceId == provider.id }?.status) {
      "failed" -> Txt("Update failed", Fast.type.footnote, colors.dangerForeground)
      "unchanged" -> Txt("Version unchanged", Fast.type.footnote, colors.foregroundMuted)
    }
    if (active is Setup.Install) {
      val total = active.total
      if (total != null && total > 0) Txt("Downloaded " + (100.0 * active.downloaded / total).toInt() + "%",
        Fast.type.footnote, colors.foreground)
      FastButton("Cancel", ButtonTone.Secondary, { store.cancel(row) }, enabled = row.writable && active.operationId != null)
    } else if (row.host.canManage) {
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (provider.driver == CLAUDE_DRIVER && row.claude.allowed) {
          FastButton("Claude accounts", ButtonTone.Secondary, accounts, enabled = available)
        }
        if (provider.enabled) {
          if (!provider.installed && provider.canInstall) {
            FastButton("Install", ButtonTone.Primary, { store.install(row, provider) }, enabled = available)
          }
          if (provider.installed && provider.canUpdate) {
            FastButton("Update", ButtonTone.Primary, { store.update(row, provider) }, enabled = available && !provider.updating)
          }
          if (provider.canSignIn && (provider.installed || !provider.canInstall)) {
            FastButton("Sign in", ButtonTone.Secondary, { store.signIn(row, provider) }, enabled = available)
          }
        } else {
          FastButton("Enable", ButtonTone.Primary, { store.setEnabled(row, provider, true) }, enabled = available)
        }
      }
    }
  }
}

@Composable
private fun SignInSheet(row: AdminRow, auth: Setup.Auth, store: AdminStore) {
  val uri = LocalUriHandler.current
  var failed by remember(auth.url) { mutableStateOf(false) }
  val cancel = { store.cancel(row) }
  AdminSheet("Sign in on " + row.host.label, cancel) {
    val url = auth.url
    val code = auth.code
    when {
      auth.flowId == null -> Txt("Sign-in is in progress on another device.", Fast.type.body, Fast.colors.foreground)
      auth.unsupported -> Txt("Finish this sign-in method on the computer.", Fast.type.body, Fast.colors.foreground)
      url != null -> {
        if (code != null) {
          Txt("Enter this device code in your browser.", Fast.type.body, Fast.colors.foreground)
          val context = LocalContext.current
          FastButton("Copy device code", ButtonTone.Secondary, {
            copyToClipboard(context, code, sensitive = true)
          }, Modifier.fillMaxWidth())
        }
        Txt(publicAddress(url), Fast.type.footnote, Fast.colors.foreground)
        FastButton("Open browser", ButtonTone.Primary, {
          fun openBrowser() {
            try {
              uri.openUri(url)
            } catch (_: IllegalArgumentException) {
              failed = true
            }
          }
          if (auth.consent != null) store.accept(row, ::openBrowser) else openBrowser()
        }, Modifier.fillMaxWidth(), enabled = row.writable)
        if (auth.acceptsCallback && auth.consent == null) {
          var value by remember(row.host.owner, auth.flowId) { mutableStateOf("") }
          AdminInput("Paste the code or final redirect URL", value, secret = true) { value = it }
          FastButton("Finish sign-in", ButtonTone.Secondary, { store.complete(row, value) },
            Modifier.fillMaxWidth(), row.writable && value.trim().length in 1..16384)
        }
        if (failed) Txt("Couldn’t open a browser.", Fast.type.footnote, Fast.colors.dangerForeground)
      }
      auth.interactionId == null -> Txt("Waiting for the provider…", Fast.type.body, Fast.colors.foreground)
    }
    if (auth.flowId != null && auth.interactionId != null) {
      val values = remember(row.host.owner, auth.flowId, auth.interactionId) { mutableStateMapOf<String, String>() }
      for (field in auth.fields) {
        AdminInput(field.label, values[field.name].orEmpty(), secret = field.secret) { values[field.name] = it }
      }
      FastButton("Finish sign-in", ButtonTone.Primary, { store.submitCredentials(row, values.toMap()) },
        Modifier.fillMaxWidth(), row.writable && auth.fields.all { values[it.name].orEmpty().length in 1..16384 })
    }
    FastButton("Cancel sign-in", ButtonTone.Secondary, cancel, Modifier.fillMaxWidth())
  }
}
