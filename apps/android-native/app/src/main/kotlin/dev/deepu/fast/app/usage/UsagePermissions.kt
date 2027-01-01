package dev.deepu.fast.app.usage

import dev.deepu.fast.app.settings.SettingsGroupCard
import dev.deepu.fast.app.settings.SettingRow
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.usage.*

@Composable
internal fun AccessCard(request: UsageAccessRequest, computer: String, enabled: Boolean, send: (UsageAction) -> Unit) {
  SettingsGroupCard {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt("Usage access · ${usageProvider(request.driver)}", Fast.type.bodyMedium, Fast.colors.foreground)
      Txt("Allow $computer to read this provider’s sign-in and local session usage for limits and costs?",
        Fast.type.footnote, Fast.colors.foregroundMuted)
      if (enabled) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        fun answer(allow: Boolean) = send(UsageAction.Access(request.instanceId, request.driver, allow))
        FastButton("Decline", ButtonTone.Secondary, { answer(false) }, Modifier.weight(1f))
        FastButton("Allow", ButtonTone.Primary, { answer(true) }, Modifier.weight(1f))
      }
    }
  }
}

@Composable
internal fun CreditOptions(credits: ResetCredits, source: CreditSource?, title: String, submit: (EnvironmentId, UsageAction) -> Unit) {
  var confirming by remember(source, credits) { mutableStateOf<UsageAction.Redeem?>(null) }
  SettingRow("Reset credits", value = "${credits.availableCount} available")
  if (source == null || credits.availableCount == 0L) return
  val account = source.account
  if (credits.options.isEmpty()) {
    if (account.sourceId == null || credits.nextCreditId != null) {
      SettingRow("Use reset credit", subtitle = credits.nextExpiresAt.takeIf { it.isPresent }?.let { "Expires ${it.localTime()}" },
        onClick = { confirming = UsageAction.Redeem(account, credits.nextCreditId) })
    }
  } else {
    credits.options.filter { it.availableCount > 0 }.forEach { option ->
      SettingRow(option.label.displayLabel() ?: "Reset credit", subtitle = option.description.displayLabel(), value = option.availableCount.toString(),
        onClick = { confirming = UsageAction.Redeem(account, option.creditId) })
    }
  }
  confirming?.let { action ->
    val label = credits.options.find { it.creditId == action.creditId }?.label?.displayLabel() ?: "reset credit"
    Txt("Use one $label for $title?",
      Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.padding(horizontal = 16.dp))
    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FastButton("Cancel", ButtonTone.Secondary, { confirming = null }, Modifier.weight(1f))
      FastButton("Use credit", ButtonTone.Primary, {
        confirming = null
        submit(source.environment, action)
      }, Modifier.weight(1f))
    }
  }
}
