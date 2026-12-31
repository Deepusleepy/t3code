package dev.deepu.fast.app.settings

import dev.deepu.fast.app.nav.AdminPage
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.speech.SpeechPreferences
import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.app.notify.NotificationPrefs
import dev.deepu.fast.app.theme.Fast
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsScreen(
  core: T3Core,
  onBack: () -> Unit,
  onOpenHost: (EnvironmentId) -> Unit,
  onPair: () -> Unit,
  onLicenses: () -> Unit,
  appearancePrefs: AppearancePrefs? = null,
  notificationPrefs: NotificationPrefs? = null,
  loadingPreferences: Boolean = false,
  onConnect: (() -> Unit)? = null,
  initialAppearance: Boolean = false,
  onCustomize: (() -> Unit)? = null,
  onAdmin: ((AdminPage) -> Unit)? = null,
  onTab: ((RootTab) -> Unit)? = null,
  layout: TabLayout = TabLayout.Default,
  onReset: suspend () -> Unit = core::reset,
) {
  val preferences = appearancePrefs ?: if (loadingPreferences) null else loadPreferences(::AppearancePrefs)
  val notifications = notificationPrefs ?: if (loadingPreferences) null else loadPreferences(::NotificationPrefs)
  val appearance = preferences?.state?.collectAsStateWithLifecycle()?.value
  var customizing by rememberSaveable { mutableStateOf(initialAppearance) }
  val list = rememberLazyListState()
  if (customizing) {
    BackHandler { customizing = false }
    if (appearance == null) SettingsPage("Appearance", null, { customizing = false }) {}
    else AppearanceScreen(appearance, preferences::set, onBack = { customizing = false })
    return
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
        if (onConnect != null) {
          GroupedRow("T3 Connect", leading = { Icon(Glyphs.Globe, Fast.colors.primaryText, Fast.size.icon) }, onClick = onConnect)
          GroupedDivider()
        }
        GroupedRow("Pair a host", leading = { Icon(Glyphs.Plus, Fast.colors.primaryText, Fast.size.icon) }, onClick = onPair)
      }
    }
    item("preferences") {
      GroupedCard(Modifier.padding(horizontal = Fast.space.gutter), header = "Preferences", footer = Words.followUp(followUp)) {
        GroupedRow(
          "Appearance",
          value = appearance?.mode?.name,
          leading = { Icon(Glyphs.Eye, Fast.colors.icon, Fast.size.icon) },
          onClick = if (appearance == null) null else { { customizing = true } },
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
    if (notifications != null) item("notifications") {
      NotificationSettings(notifications)
    }
    if (onCustomize != null) item("navigation") {
      GroupedCard(Modifier.padding(Fast.space.gutter), header = "Navigation") {
        GroupedRow("Customize tabs", onClick = onCustomize)
        if (onTab != null) for (tab in layout.order) {
          if (tab !in layout.hidden && tab != TabDestination.Issues && tab != TabDestination.Schedules) continue
          GroupedDivider()
          GroupedRow(tab.name, onClick = { onTab(RootTab.valueOf(tab.name)) })
        }
      }
    }
    if (onAdmin != null) item("manage") {
      GroupedCard(Modifier.padding(horizontal = Fast.space.gutter), header = "Manage") {
        AdminPage.entries.forEachIndexed { index, page ->
          if (index > 0) GroupedDivider()
          GroupedRow(page.title, onClick = { onAdmin(page) })
        }
      }
    }
    item("speech") { SpeechPreferences(core) }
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
        ConfirmButton("Reset local data", "Tap again to reset", onConfirm = { scope.launch { onReset() } }, modifier = Modifier.fillMaxWidth())
      }
    }
  }
}

@Composable
private fun <T : Any> loadPreferences(create: (Context) -> T): T? {
  val app = LocalContext.current.applicationContext
  return produceState<T?>(null, app) {
    value = withContext(Dispatchers.IO) { create(app) }
  }.value
}

private enum class NotificationAccess { Allowed, Requestable, Blocked }

internal fun openNotificationSettings(context: Context) {
  try {
    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
  } catch (_: ActivityNotFoundException) {
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
  }
}

@Composable
private fun NotificationSettings(prefs: NotificationPrefs) {
  val mode by prefs.mode.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val activity = LocalActivity.current
  fun access(): NotificationAccess {
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      return if (!prefs.requested || activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true) {
        NotificationAccess.Requestable
      } else NotificationAccess.Blocked
    }
    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    return if (manager.areNotificationsEnabled()) NotificationAccess.Allowed else NotificationAccess.Blocked
  }
  var permission by remember(context, prefs) { mutableStateOf(access()) }
  val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
    permission = access()
  }
  LifecycleResumeEffect(context, prefs) {
    permission = access()
    onPauseOrDispose {}
  }
  val allowed = permission == NotificationAccess.Allowed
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
    if (!allowed && mode != NotificationMode.Off) {
      val button = Modifier.padding(Fast.space.cardPad).fillMaxWidth().heightIn(min = 48.dp)
      if (permission == NotificationAccess.Requestable && Build.VERSION.SDK_INT >= 33) {
        FastButton("Allow notifications", ButtonTone.Primary, {
          prefs.markRequested()
          request.launch(Manifest.permission.POST_NOTIFICATIONS)
        }, button)
      } else {
        FastButton("Open Android settings", ButtonTone.Primary, { openNotificationSettings(context) }, button)
      }
    }
  }
}

fun appVersion(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEFAULT_CLIENT == "fake") " · demo host" else ""
