package dev.deepu.fast.app.settings

import dev.deepu.fast.app.ui.displayConnection
import dev.deepu.fast.app.schedules.ScheduledTasksScreen
import dev.deepu.fast.core.schedules.schedules
import dev.deepu.fast.app.ui.TerceBrand
import dev.deepu.fast.app.theme.TextSize
import dev.deepu.fast.app.palette.TabLayoutPrefs
import dev.deepu.fast.app.palette.rememberTabLayoutPrefs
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.actions.ArchivedScreen
import dev.deepu.fast.app.diagnostics.DiagnosticActions
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.nav.AdminPage
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.app.notify.NotificationPrefs
import dev.deepu.fast.app.speech.SpeechPreferences
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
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
  onLabs: (() -> Unit)? = null,
  notificationPrefs: NotificationPrefs? = null,
  loadingPreferences: Boolean = false,
  onConnect: (() -> Unit)? = null,
  initialPage: Route.SettingsPage = Route.SettingsPage.Index,
  isTab: Boolean = false,
  onPage: ((Route.SettingsPage) -> Unit)? = null,
  onCustomize: (() -> Unit)? = null,
  onAdmin: ((AdminPage) -> Unit)? = null,
  onTab: ((RootTab) -> Unit)? = null,
  tabs: TabLayoutPrefs = rememberTabLayoutPrefs(),
  onReset: suspend () -> Unit = core::reset,
) {
  val preferences = DevicePreferences.get(LocalContext.current).appearance
  val notifications = notificationPrefs ?: DevicePreferences.get(LocalContext.current).notifications.collectAsStateWithLifecycle().value
  val appearance = preferences.state.collectAsStateWithLifecycle().value
  var page by rememberSaveable(initialPage) {
    mutableStateOf<Setting?>(when (initialPage) {
      Route.SettingsPage.Index -> null
      else -> Setting.valueOf(initialPage.name)
    })
  }
  val environments by core.environments.collectAsStateWithLifecycle()
  val index = rememberSaveableStateHolder()
  val back = {
    if (initialPage != Route.SettingsPage.Index) onBack() else page = null
  }
  BackHandler(page != null && onPage == null) { back() }
  fun open(row: Setting) {
    if (onPage == null) page = row else onPage(Route.SettingsPage.valueOf(row.name))
  }
  fun admin(destination: AdminPage) = onAdmin?.let { open -> { open(destination) } }
  fun tab(destination: RootTab) = onTab?.let { open -> { open(destination) } }
  val current = page
  if (current == null) {
    index.SaveableStateProvider("index") {
      SettingsIndex(tabs.layout, appearance.mode.label, environments.size, true, onBack,
        (LocalContext.current.applicationContext as? FastApp)?.connect?.signedInAs != null,
        pushed = !isTab) { row ->
        when (row) {
          Setting.Labs -> onLabs
          Setting.Account -> onConnect
          Setting.Access -> admin(AdminPage.Access)
          Setting.Providers -> admin(AdminPage.Providers)
          Setting.Projects -> admin(AdminPage.Projects)
          Setting.Tools -> admin(AdminPage.Mcp)
          Setting.Source -> if (onTab == null && onAdmin == null) null else { { open(row) } }
          Setting.Pulls -> tab(RootTab.Pulls)
          Setting.Issues -> tab(RootTab.Issues)
          Setting.Chats -> tab(RootTab.Chats)
          Setting.Inbox -> tab(RootTab.Inbox)
          Setting.Usage -> tab(RootTab.Usage)
          else -> { { open(row) } }
        }
      }
    }
    return
  }
  val scope = rememberCoroutineScope()
  when (current) {
    Setting.Appearance -> AppearanceScreen(appearance, preferences::update, back)
    Setting.Archive -> ArchivedScreen(core, back)
    Setting.Scheduled -> ScheduledTasksScreen(remember(core) { core.schedules(scope) }, back)
    Setting.Navigation -> NavigationSettings(tabs, preferences.personalization, back, onCustomize)
    Setting.Rows -> {
      val home = rememberHomePrefs()
      val prefs = preferences.personalization
      val state by prefs.state.collectAsStateWithLifecycle()
      ThreadRows(state, prefs::update, home.options.foldersMode, home.loaded, home::folders, back)
    }
    Setting.Chat, Setting.Threads, Setting.Worktrees -> ComputerDefaults(core, current, onPair, back)
    else -> SettingsPage(current.title, null, back) {
      item(key = current, contentType = "page") {
        val inset = Modifier.padding(Fast.space.gutter)
        when (current) {
          Setting.Computers -> Computers(core, environments, onOpenHost, onPair)
          Setting.Notifications -> if (notifications != null) NotificationSettings(notifications)
          Setting.Voice -> SpeechPreferences(core)
          Setting.General -> AndroidPreferences("Language", Settings.ACTION_LOCALE_SETTINGS, "Terce Code is available in English.")
          Setting.Keyboard -> AndroidPreferences("Manage keyboards", Settings.ACTION_INPUT_METHOD_SETTINGS, "Choose which keyboards you can use on this phone.")
          Setting.Widgets -> Widgets()
          Setting.Source -> SettingsGroupCard(inset) {
            SettingRow("Source control", onClick = admin(AdminPage.SourceControl))
            SettingDivider()
            SettingRow("Pull requests", onClick = tab(RootTab.Pulls))
            SettingDivider()
            SettingRow("Issues", onClick = tab(RootTab.Issues))
            SettingDivider()
            SettingRow("Workflow runs", onClick = admin(AdminPage.Workflows))
          }
          Setting.Diffs -> {
            SettingsCard(inset, header = "Text size", footer = "This changes text size throughout Terce Code.") {
              ChoiceRows(TextSize.entries, appearance.textSize, label = { it.label }) { size ->
                preferences.update { it.copy(textSize = size) }
              }
            }
          }
          Setting.About -> {
            SettingsGroupCard(inset) {
              TerceBrand(appVersion(), Modifier.padding(14.dp))
              SettingDivider()
              SettingRow("Open source licenses", onClick = onLicenses)
            }
            DiagnosticActions(core)
          }
          Setting.Maintenance -> Block {
            Txt("Reset removes cached threads, saved computers and unsent messages from this phone. Your computers keep their threads. You’ll need to pair again.", Fast.type.footnote, Fast.colors.foregroundMuted)
            ConfirmButton("Reset local data", "Tap again to reset", onConfirm = { scope.launch { onReset() } }, modifier = Modifier.fillMaxWidth())
          }
          else -> Unit
        }
      }
    }
  }
}

@Composable
private fun Computers(core: T3Core, computers: List<EnvironmentModel>, open: (EnvironmentId) -> Unit, pair: () -> Unit) {
  SettingsGroupCard(Modifier.padding(Fast.space.gutter)) {
    if (computers.isEmpty()) {
      SettingRow("No computers yet", subtitle = "Connect a computer running T3 Code to see its threads here.")
      SettingDivider()
    }
    for (computer in computers) key(computer.id) {
      val host = core.host(computer.id)?.model?.collectAsStateWithLifecycle()?.value
      val displayed = computer.displayConnection()
      SettingRow(
        computer.label,
        subtitle = HostWords.summary(displayed, host),
        leading = { ToneDot(HostWords.status(displayed, host).tone) },
        onClick = { open(computer.id) },
      )
      SettingDivider()
    }
    SettingRow("Connect a computer", leading = { Icon(Glyphs.Plus, Fast.colors.primaryText, Fast.size.icon) }, onClick = pair)
  }
}

@Composable
@NonRestartableComposable
private fun AndroidPreferences(title: String, action: String, footer: String) {
  val context = LocalContext.current
  SettingsGroupCard(Modifier.padding(Fast.space.gutter), footer = footer) {
    SettingRow(title, subtitle = "Open Android settings", onClick = {
      try {
        context.startActivity(Intent(action))
      } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
      }
    })
  }
}

@Composable
private fun Widgets() {
  val context = LocalContext.current
  val manager = remember(context) { android.appwidget.AppWidgetManager.getInstance(context) }
  val canPin = remember(manager) { manager.isRequestPinAppWidgetSupported }
  val provider = remember(context) { android.content.ComponentName(context, dev.deepu.fast.app.widget.FastWidgetProvider::class.java) }
  Block {
    Txt("Open recent threads or start a new one from your Home Screen.", Fast.type.body, Fast.colors.foreground)
    if (canPin) {
      FastButton("Add widget", ButtonTone.Primary, { manager.requestPinAppWidget(provider, null, null) })
    } else Txt("Touch and hold your Home Screen, then choose Widgets → Fast.", Fast.type.footnote, Fast.colors.foregroundMuted)
  }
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
  Block {
    Txt("Beta 1 alerts arrive while Terce Code is open or recently active. They can’t wake a force-stopped app. Remote push is coming in Beta 2.", Fast.type.footnote, Fast.colors.foregroundMuted)
    Txt("Choose which alerts you want, then allow notifications in Android.", Fast.type.footnote, Fast.colors.foregroundMuted)
  }
  SettingsCard(Modifier.padding(Fast.space.gutter), header = "Agent activity", footer = status) {
    ChoiceRows(
      NotificationMode.entries, mode,
      label = {
        when (it) {
          NotificationMode.Off -> "Off"
          NotificationMode.NeedsAttentionOnly -> "Needs attention only"
          NotificationMode.All -> "All"
        }
      },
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

fun appVersion(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEFAULT_CLIENT == "fake") " · demo" else ""
