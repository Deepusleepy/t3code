package dev.deepu.fast.app.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(core: T3Core, onBack: () -> Unit, onOpenHost: (EnvironmentId) -> Unit, onPair: () -> Unit, onLicenses: () -> Unit) {
  val environments by core.environments.collectAsStateWithLifecycle()
  val followUp by core.followUp.collectAsStateWithLifecycle()
  val scope = rememberCoroutineScope()
  SettingsPage("Settings", null, onBack) {
    section("Hosts")
    if (environments.isEmpty()) {
      item(key = "no-hosts") {
        Block { Txt("No hosts yet. Pair a computer running T3 Code to see its threads here.", Fast.type.footnote, Fast.colors.foregroundMuted) }
      }
    }
    items(environments.size, key = { "host:${environments[it].id.value}" }, contentType = { "host" }) { index ->
      HostRow(core, environments[index], onOpenHost)
    }
    item(key = "pair") { Block { FastButton("Pair a host", ButtonTone.Secondary, onClick = onPair, modifier = Modifier.fillMaxWidth()) } }
    section("Threads")
    item(key = "follow-up") {
      SettingRow("While the agent works", Words.followUp(followUp), onClick = { core.followUp(if (followUp == FollowUp.Steer) FollowUp.Queue else FollowUp.Steer) })
    }
    section("App")
    item(key = "version") { SettingRow("Version", appVersion(), onClick = null) }
    item(key = "licenses") { SettingRow("Open source licenses", "The libraries this app is built on, and T3 Code's own license", onClick = onLicenses) }
    item(key = "reset") {
      Block {
        Txt(
          "Reset removes cached threads, saved hosts and unsent messages from this phone. Hosts keep their threads. You will pair again.",
          Fast.type.footnote,
          Fast.colors.foregroundMuted,
        )
        ConfirmButton("Reset local data", "Tap again to reset", onConfirm = { scope.launch { core.reset() } }, modifier = Modifier.fillMaxWidth())
      }
    }
  }
}

@Composable
private fun HostRow(core: T3Core, environment: EnvironmentModel, onOpenHost: (EnvironmentId) -> Unit) {
  val host = core.host(environment.id)?.model?.collectAsStateWithLifecycle()?.value
  SettingRow(
    environment.label,
    HostWords.summary(environment, host),
    onClick = { onOpenHost(environment.id) },
    leading = { ToneDot(HostWords.status(environment, host).tone) },
  )
}

fun appVersion(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEFAULT_CLIENT == "fake") " · demo host" else ""
