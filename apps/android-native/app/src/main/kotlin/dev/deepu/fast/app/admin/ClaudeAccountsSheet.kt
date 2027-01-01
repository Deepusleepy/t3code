package dev.deepu.fast.app.admin

import dev.deepu.fast.app.settings.SettingsGroupCard
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.admin.*

@Composable
fun ClaudeAccountsSheet(row: AdminRow, store: AdminStore, onDismiss: () -> Unit) {
  var logout by remember(row.host) { mutableStateOf<AdminProvider?>(null) }
  var adding by remember(row.host) { mutableStateOf(false) }
  val confirmation = logout?.let { account -> row.claudeAccounts.find { it == account } }
  if (confirmation != null) {
    ConfirmChange("Sign out", (confirmation.email ?: confirmation.name).maskEmails(), row.host.label.maskEmails(),
      "This stops sessions using this Claude login. Your thread history stays available.",
      { logout = null }) { store.logoutClaudeAccount(row, confirmation) }
    return
  }
  val enabled = row.writable && row.setup == null
  AdminSheet("Claude accounts", onDismiss) {
    Txt("On " + row.host.label.maskEmails() + " · Switching sets the default for new threads. Project defaults still apply.",
      Fast.type.footnote, Fast.colors.foregroundMuted)
    when {
      row.busy -> Txt("Working…", Fast.type.footnote, Fast.colors.foregroundMuted)
      row.problem != null -> {
        Txt("Couldn’t confirm the account change. Refresh before trying again.", Fast.type.footnote, Fast.colors.dangerForeground)
        FastButton("Refresh", ButtonTone.Secondary, store::refresh)
      }
    }
    for (account in row.claudeAccounts) key(account.id) {
      val model = row.claudeModel(account)
      val current = row.claude.defaultInstance == account.id
      val status = when {
        !account.enabled -> "Disabled"
        !account.installed -> "Not installed"
        account.auth == "authenticated" -> "Signed in"
        account.auth == "unauthenticated" -> "Signed out"
        else -> "Sign-in unknown"
      }
      SettingsGroupCard {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Txt(if (account.isDefault && account.name == account.id) "Claude" else account.name.maskEmails(), Fast.type.bodyBold, Fast.colors.foreground)
          AccountIdentity(listOfNotNull(account.email ?: account.accountLabel, status).joinToString(" · "))
          if (current) Txt("Default · " + row.claude.defaultModel.orEmpty(), Fast.type.footnoteMedium, Fast.colors.primaryText)
          if (!current && model != null) Txt("New threads will use $model.", Fast.type.footnote, Fast.colors.foregroundMuted)
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!current && model != null) FastButton("Switch", ButtonTone.Primary,
              { store.switchClaudeAccount(row, account) }, enabled = enabled)
            if (account.supportsClaudeLogout) FastButton("Sign out", ButtonTone.Secondary, { logout = account }, enabled = enabled)
          }
        }
      }
    }
    if (adding) {
      var name by remember { mutableStateOf("") }
      var folder by remember { mutableStateOf("") }
      Txt("Use a Claude config folder already signed in on this computer.", Fast.type.footnote, Fast.colors.foregroundMuted)
      AdminInput("Account name", name) { name = it }
      AdminInput("Config folder", folder) { folder = it }
      FastButton("Add", ButtonTone.Primary, {
        store.addClaudeAccount(row, name, folder)
        adding = false
      }, Modifier.fillMaxWidth(), enabled && name.isNotBlank() && folder.isNotBlank())
      FastButton("Cancel", ButtonTone.Secondary, { adding = false }, Modifier.fillMaxWidth())
    } else {
      if (row.claude.allowed && !row.claude.locked("providerInstances")) {
        FastButton("Add account", ButtonTone.Primary, { adding = true }, Modifier.fillMaxWidth(), enabled)
      }
      FastButton("Done", ButtonTone.Secondary, onDismiss, Modifier.fillMaxWidth())
    }
  }
}
