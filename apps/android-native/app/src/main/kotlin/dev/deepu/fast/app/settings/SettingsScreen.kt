package dev.deepu.fast.app.settings

import android.app.NotificationManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.notify.NotificationChannels
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.app.notify.NotificationPrefs
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
  core: T3Core,
  onBack: () -> Unit,
  onOpenHost: (EnvironmentId) -> Unit,
  onPair: () -> Unit,
  onLicenses: () -> Unit,
  onRequestNotificationPermission: (() -> Unit)? = null,
  appearancePrefs: AppearancePrefs? = null,
  notificationPrefs: NotificationPrefs? = null,
) {
  val app = LocalContext.current.applicationContext
  val preferences = appearancePrefs ?: remember(app) { AppearancePrefs(app) }
  val notifications = notificationPrefs ?: remember(app) { NotificationPrefs(app) }
  val appearance by preferences.state.collectAsStateWithLifecycle()
  var customizing by rememberSaveable { mutableStateOf(false) }
  val list = rememberLazyListState()
  FastThemeProvider(appearance = appearance) {
    if (customizing) {
      BackHandler { customizing = false }
      AppearanceScreen(appearance, preferences::set, onBack = { customizing = false })
      return@FastThemeProvider
    }
    val environments by core.environments.collectAsStateWithLifecycle()
    val followUp by core.followUp.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    SettingsPage("Settings", null, onBack, list) {
      item("hosts") {
        GroupedCard(Modifier.padding(Fast.space.gutter), header = "Hosts") {
          if (environments.isEmpty()) {
            GroupedRow("No hosts yet", subtitle = "Pair a computer running T3 Code to see its threads here.")
            GroupedDivider()
          }
          for (environment in environments) key(environment.id) {
            val host = core.host(environment.id)?.model?.collectAsStateWithLifecycle()?.value
            GroupedRow(
              environment.label,
              subtitle = HostWords.summary(environment, host),
              leading = { ToneDot(HostWords.status(environment, host).tone) },
              onClick = { onOpenHost(environment.id) },
            )
            GroupedDivider()
          }
          GroupedRow("Pair a host", leading = { Icon(Glyphs.Plus, Fast.colors.primaryText, Fast.size.icon) }, onClick = onPair)
        }
      }
      item("preferences") {
        GroupedCard(Modifier.padding(horizontal = Fast.space.gutter), header = "Preferences", footer = Words.followUp(followUp)) {
          GroupedRow(
            "Appearance",
            value = appearance.mode.name,
            leading = { Icon(Glyphs.Eye, Fast.colors.icon, Fast.size.icon) },
            onClick = { customizing = true },
          )
          GroupedDivider()
          GroupedRow(
            "While the agent works",
            value = followUp.name,
            leading = { Icon(Glyphs.Message, Fast.colors.icon, Fast.size.icon) },
            onClick = { core.followUp(if (followUp == FollowUp.Steer) FollowUp.Queue else FollowUp.Steer) },
          )
        }
      }
      item("notifications") {
        NotificationSettings(notifications, onRequestNotificationPermission)
      }
      item("about") {
        GroupedCard(Modifier.padding(horizontal = Fast.space.gutter), header = "About") {
          GroupedRow("Version", value = appVersion())
          GroupedDivider()
          GroupedRow("Open source licenses", onClick = onLicenses)
        }
      }
      item("reset") {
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
}

@Composable
private fun NotificationSettings(prefs: NotificationPrefs, onRequestPermission: (() -> Unit)?) {
  val mode by prefs.mode.collectAsStateWithLifecycle()
  val context = LocalContext.current
  var allowed by remember { mutableStateOf(false) }
  LifecycleResumeEffect(context) {
    allowed = NotificationChannels.allowed(context, checkNotNull(context.getSystemService(NotificationManager::class.java)))
    onPauseOrDispose {}
  }
  val status = when {
    !allowed && mode != NotificationMode.Off -> "Notifications are blocked. Allow them in Android settings to receive alerts."
    Build.VERSION.SDK_INT < 33 -> null
    allowed -> "Android permission granted"
    else -> "Android permission not granted"
  }
  GroupedCard(Modifier.padding(Fast.space.gutter), header = "Notifications", footer = status) {
    ChoiceRows(
      NotificationMode.entries, mode,
      label = { if (it == NotificationMode.NeedsAttentionOnly) "Needs attention only" else it.name },
      onSelect = prefs::setMode,
    )
    if (!allowed && mode != NotificationMode.Off && Build.VERSION.SDK_INT >= 33 && onRequestPermission != null) {
      FastButton("Allow notifications", ButtonTone.Primary, onRequestPermission, Modifier.padding(Fast.space.cardPad).fillMaxWidth())
    }
  }
}

fun appVersion(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEFAULT_CLIENT == "fake") " · demo host" else ""
