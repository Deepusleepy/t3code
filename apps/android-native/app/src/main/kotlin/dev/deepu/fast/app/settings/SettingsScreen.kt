package dev.deepu.fast.app.settings

import dev.deepu.fast.app.nav.AdminPage
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabLayout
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import dev.deepu.fast.app.actions.ArchivedScreen
import dev.deepu.fast.app.home.rememberHomePrefs
import dev.deepu.fast.app.projects.ActionSheet
import dev.deepu.fast.app.diagnostics.DiagnosticActions
import dev.deepu.fast.core.runtime.EnvironmentModel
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
  var page by rememberSaveable { mutableStateOf(if (initialAppearance) Setting.Appearance else null) }
  val environments by core.environments.collectAsStateWithLifecycle()
  val index = rememberSaveableStateHolder()
  val back = { page = null }
  BackHandler(page != null) { back() }
  fun admin(destination: AdminPage) = onAdmin?.let { open -> { open(destination) } }
  fun tab(destination: RootTab) = onTab?.let { open -> { open(destination) } }
  val current = page
  if (current == null) {
    index.SaveableStateProvider("index") {
      SettingsIndex(layout, appearance?.mode?.label, environments.size, notifications != null, onBack) { row ->
        when (row) {
          Setting.Account -> onConnect
          Setting.Navigation -> onCustomize
          Setting.Access -> admin(AdminPage.Access)
          Setting.Providers -> admin(AdminPage.Providers)
          Setting.Projects -> admin(AdminPage.Projects)
          Setting.Tools -> admin(AdminPage.Mcp)
          Setting.Source -> if (onTab == null && onAdmin == null) null else { { page = row } }
          Setting.Scheduled -> tab(RootTab.Schedules)
          Setting.Pulls -> tab(RootTab.Pulls)
          Setting.Issues -> tab(RootTab.Issues)
          Setting.Chats -> tab(RootTab.Chats)
          Setting.Inbox -> tab(RootTab.Inbox)
          Setting.Usage -> tab(RootTab.Usage)
          else -> { { page = row } }
        }
      }
    }
    return
  }
  val scope = rememberCoroutineScope()
  when (current) {
    Setting.Appearance -> if (appearance != null) AppearanceScreen(appearance, preferences::set, back)
      else SettingsPage(current.title, null, back) {}
    Setting.Archive -> ArchivedScreen(core, back)
    Setting.Threads, Setting.Worktrees -> ComputerDefaults(core, current, onPair, back)
    else -> SettingsPage(current.title, null, back) {
      item(key = current, contentType = "page") {
        val inset = Modifier.padding(Fast.space.gutter)
        when (current) {
          Setting.Computers -> Computers(core, environments, onOpenHost, onPair)
          Setting.Notifications -> if (notifications != null) NotificationSettings(notifications)
          Setting.Chat -> ChatPreferences(core)
          Setting.Voice -> SpeechPreferences(core)
          Setting.General -> AndroidPreferences("Language", Settings.ACTION_LOCALE_SETTINGS, "Fast is available in English.")
          Setting.Keyboard -> AndroidPreferences("Manage keyboards", Settings.ACTION_INPUT_METHOD_SETTINGS, "Choose which keyboards you can use on this phone.")
          Setting.Widgets -> Widgets()
          Setting.Rows -> {
            val home = rememberHomePrefs()
            SettingsCard(inset, header = "Thread list") {
              SwitchRow("Group by folder", home.options.foldersMode, home.loaded, change = home::folders)
            }
          }
          Setting.Source -> GroupedCard(inset) {
            GroupedRow("Source control", onClick = admin(AdminPage.SourceControl))
            GroupedDivider()
            GroupedRow("Pull requests", onClick = tab(RootTab.Pulls))
            GroupedDivider()
            GroupedRow("Issues", onClick = tab(RootTab.Issues))
            GroupedDivider()
            GroupedRow("Workflow runs", onClick = admin(AdminPage.Workflows))
          }
          Setting.Diffs -> if (appearance != null) {
            SettingsCard(inset, header = "Text size", footer = "This changes text size throughout Fast.") {
              ChoiceRows(TextSize.entries, appearance.textSize, label = { it.label }) {
                preferences.set(appearance.copy(textSize = it))
              }
            }
          }
          Setting.Labs -> if (appearance != null) {
            SettingsCard(inset, header = "Fast") {
              SwitchRow("Inbox", appearance.inbox, subtitle = "See threads that need attention.") { preferences.set(appearance.copy(inbox = it)) }
              GroupedDivider()
              SwitchRow("Quick compose", appearance.quickCompose, subtitle = "Start a thread from Home.") { preferences.set(appearance.copy(quickCompose = it)) }
            }
          }
          Setting.About -> {
            SettingsCard(inset, header = "Fast") {
              GroupedRow("Version", value = appVersion())
              GroupedDivider()
              GroupedRow("Open source licenses", onClick = onLicenses)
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
  GroupedCard(Modifier.padding(Fast.space.gutter)) {
    if (computers.isEmpty()) {
      GroupedRow("No computers yet", subtitle = "Connect a computer running T3 Code to see its threads here.")
      GroupedDivider()
    }
    for (computer in computers) key(computer.id) {
      val host = core.host(computer.id)?.model?.collectAsStateWithLifecycle()?.value
      GroupedRow(
        computer.label,
        subtitle = HostWords.summary(computer, host),
        leading = { ToneDot(HostWords.status(computer, host).tone) },
        onClick = { open(computer.id) },
      )
      GroupedDivider()
    }
    GroupedRow("Connect a computer", leading = { Icon(Glyphs.Plus, Fast.colors.primaryText, Fast.size.icon) }, onClick = pair)
  }
}

private val FollowUp.label get() = when (this) {
  FollowUp.Steer -> "Steer"
  FollowUp.Queue -> "Queue"
}

@Composable
private fun ChatPreferences(core: T3Core) {
  val selected by core.followUp.collectAsStateWithLifecycle()
  var choosing by rememberSaveable { mutableStateOf(false) }
  val title = "While agent works"
  GroupedCard(Modifier.padding(Fast.space.gutter), footer = "Hold Send to choose for just one message.") {
    GroupedRow(title, value = selected.label, onClick = { choosing = true })
  }
  if (choosing) ActionSheet(title, { choosing = false }) {
    GroupedCard {
      ChoiceRows(FollowUp.entries, selected, label = { it.label }, detail = {
        when (it) {
          FollowUp.Steer -> "Send now to guide the current turn."
          FollowUp.Queue -> "Send when the current turn ends."
        }
      }) {
        core.followUp(it)
        choosing = false
      }
    }
  }
}

@Composable
private fun AndroidPreferences(title: String, action: String, footer: String) {
  val context = LocalContext.current
  GroupedCard(Modifier.padding(Fast.space.gutter), footer = footer) {
    GroupedRow(title, subtitle = "Open Android settings", onClick = {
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
  Block {
    Txt("Beta 1 alerts arrive while Fast is open or recently active. They can’t wake a force-stopped app. Remote push is coming in Beta 2.", Fast.type.footnote, Fast.colors.foregroundMuted)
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
