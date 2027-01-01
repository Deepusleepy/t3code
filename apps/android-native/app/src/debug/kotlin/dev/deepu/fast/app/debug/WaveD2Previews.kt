package dev.deepu.fast.app.debug

import dev.deepu.fast.app.theme.AppearanceState
import dev.deepu.fast.app.theme.Personalization
import dev.deepu.fast.app.theme.NavigationOrder
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalDensity
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.usage.UsageState
import dev.deepu.fast.app.usage.UsageScreen
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.dock.navTab
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.labs.*
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.settings.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.app.usage.Metric
import dev.deepu.fast.app.usage.UsageContent
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.FollowUp
import dev.deepu.fast.core.projects.AdminMachine
import dev.deepu.fast.core.usage.*
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sin

private val names = listOf("MacBook Pro", "Studio PC")
private val computers = names.mapIndexed { index, name -> EnvironmentId("demo-$index") to name }.toMap()

@Composable
internal fun CompactUsage(session: SessionIdentity) {
  val scope = rememberCoroutineScope()
  val state = remember(scope) {
    val samples = sampleHosts().associateBy { it.environment }
    UsageState(UsageMonitor(scope) { id, _ -> ToolResult.Ok(requireNotNull(samples.getValue(id).snapshot), session) }, null)
  }
  val list = rememberLazyListState()
  val density = LocalDensity.current
  LaunchedEffect(state, session) {
    state.monitor.setHosts(computers.keys.associateWith { session })
    snapshotFlow { list.layoutInfo.totalItemsCount }.first { it >= 4 }
    list.scrollToItem(0, with(density) { 82.dp.roundToPx() })
  }
  Box(Modifier.fillMaxSize()) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 8.dp
    UsageScreen(state, hostLabels = computers, bottom = bottom + dev.deepu.fast.app.dock.DockHeight, limitsList = list)
    Box(Modifier.align(Alignment.BottomCenter).padding(bottom = bottom)) {
      FloatingDock(TabLayout.Default, RootTab.Usage, true, 9, true, {}, {}, {}, {})
    }
  }
}

@Composable
internal fun SettingsPreview(state: String, dark: Boolean, glass: Boolean, exit: () -> Unit) {
  FastDesign.Theme(FastSurface.Settings, dark) {
    WindowGlassHost(glass, Modifier.background(Fast.colors.screen)) {
      PageBackdrop {
        if (state == "b5_settings_search") {
          SettingsIndex(TabLayout.Default, "System", computers.size, true, exit, connected = true, initiallySearching = true) { {} }
        } else {
          LabsScreen(labsHosts(), exit)
        }
      }
    }
  }
}

@Composable
fun WaveD2Preview(state: String, dark: Boolean, glass: Boolean) {
  val metric = when (state) {
    "usage_from_thread", "25_usage_limits" -> Metric.Limits
    "26_usage_cost" -> Metric.Cost
    "27_usage_tokens" -> Metric.Tokens
    else -> null
  }
  val pushed = state == "usage_from_thread"
  val dock = metric != null && !pushed || state == "28_settings"
  key(state, dark, glass) {
    var appearance by remember { mutableStateOf(AppearanceState(liquidGlass = glass)) }
    var preferences by remember { mutableStateOf(Personalization()) }
    var delivery by remember { mutableStateOf(FollowUp.Steer) }
    var folders by remember { mutableStateOf(false) }
    val tabs = preferences.tabs ?: NavigationOrder()
    FastDesign.Theme(if (metric == null) FastSurface.Settings else FastSurface.Usage, dark) {
      GlassBackdropHost(rememberGlassEnvironment(appearance.liquidGlass), backdropModifier = { previewDockEdges(dock) }, backdrop = {
        if (metric != null) {
          UsageContent(remember { sampleHosts() }, computers, initial = metric,
            onBack = if (pushed) ({}) else null, initialHost = if (pushed) computers.keys.first() else null)
        } else when (state) {
          "host_detail" -> SampleHost()
          "28_settings" -> SettingsIndex(TabLayout.Default, appearance.mode.label, 2, true, {}, true) { {} }
          "29_settings_appearance" -> AppearanceScreen(appearance, { appearance = it(appearance) }) {}
          "30_settings_chat" -> SettingsPage("Chat", null, {}) {
            chatOptions(preferences, { preferences = it(preferences) }, delivery) { delivery = it }
          }
          "31_settings_labs" -> SampleLabs()
          "32_settings_rows" -> ThreadRows(preferences, { preferences = it(preferences) }, folders, true, { folders = it }) {}
          "33_settings_tabs" -> NavigationTabs(tabs, {}) { preferences = preferences.copy(tabs = it) }
          else -> error("Unknown Wave D2 preview")
        }
      }, chrome = if (!dock) null else ({
        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 8.dp)) {
          SampleDock(tabs.preview, if (metric == null) TabDestination.Settings else TabDestination.Usage)
        }
      }))
    }
  }
}

@Composable
private fun SampleHost() {
  val original = remember { EnvironmentModel(computers.keys.first(), "Deepu's MacBook Pro", "", LinkStatus.Online) }
  var model by remember { mutableStateOf(original) }
  val status = HostStatus("Connected over T3 Connect", HostTone.Good)
  SettingsPage(model.label, status.text, {}) {
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    item { ResourceCard(inset, model, status, listOf("CPU · 18%", "RAM · 12 GB / 32 GB")) {} }
    item { NameBlock(model, inset) { model = original.copy(label = it ?: original.label) } }
    item {
      SettingsGroupCard(inset, "Preferences") {
        var enabled by remember { mutableStateOf(true) }
        var prompts by remember { mutableStateOf(true) }
        SettingRow(HostWords.HOME, subtitle = HostWords.visibility(enabled), trailing = { FastSwitch(enabled, { enabled = it }) })
        SettingDivider()
        SettingRow("Prompt suggestions", trailing = { FastSwitch(prompts, { prompts = it }) })
      }
    }
    item {
      SettingsGroupCard(inset, "Connections & linked computers") {
        SettingRow("Linked computers", onClick = {})
        SettingDivider()
        SettingRow("T3 Connect tunnel · Active", onClick = {})
        SettingDivider()
        SettingRow("Local network · Standby", onClick = {})
      }
    }
  }
}

@Composable
private fun SampleDock(tabs: List<TabDestination>, active: TabDestination) {
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val narrow = maxWidth <= 355.dp
    val height = if (narrow) 52.dp else 58.dp
    GlassBlurBand(GlassStyle.Control) { band ->
      Row(Modifier.fillMaxWidth().padding(horizontal = if (narrow) 8.dp else 16.dp).then(band),
        Arrangement.spacedBy(if (narrow) 5.dp else 10.dp), Alignment.CenterVertically) {
        val circle = Modifier.size(height).glassSurface(GlassStyle.Control, height / 2, Fast.colors.control)
        Box(circle, contentAlignment = Alignment.Center) {
          Icon(Glyphs.Inbox, Fast.colors.foreground, 25.dp)
          Box(Modifier.align(Alignment.TopEnd).offset((-4).dp, 4.dp).size(19.dp).badgeSurface(), contentAlignment = Alignment.Center) {
            Txt("9", Fast.type.section, Color.White)
          }
        }
        Row(Modifier.weight(1f).height(height).glassSurface(GlassStyle.Control, height / 2, Fast.colors.control, stretch = true).padding(4.dp)) {
          for (tab in tabs) {
            val item = tab.navTab({}) {}
            val current = tab == active
            Box(Modifier.weight(1f).fillMaxHeight().then(if (current) Modifier.dockSelection(Fast.colors.choice) else Modifier),
              contentAlignment = Alignment.Center) {
              Icon(if (current) item.selectedGlyph else item.glyph, if (current) Fast.colors.focus else Fast.colors.foreground, 25.dp)
            }
          }
        }
        Box(circle, contentAlignment = Alignment.Center) { NewThreadIcon(27.dp) }
      }
    }
  }
}

@Composable
private fun SampleLabs() {
  var fast by remember { mutableStateOf(FastLabsState()) }
  var experiments by remember { mutableStateOf(ExperimentalState()) }
  val hosts = labsHosts()
  CompositionLocalProvider(LocalFastLabs provides fast) {
    LabsContent(hosts, experiments, { fast = it(fast) }, { experiments = it(experiments) }) {}
  }
}

@Composable
private fun labsHosts() = computers.map { (id, name) ->
    val machine = AdminMachine(Owner(id, 1), name, true, true, true)
    LabsHost(machine, HostExperiment.entries.filterNot { it == HostExperiment.DeleteOldToolCalls }.associateWith { feature ->
      var checked by remember { mutableStateOf(feature == HostExperiment.ThreadGroups) }
      HostSetting(checked) { checked = it }
    })
  }

private data class SampleProvider(val driver: String, val seed: Int, val scale: Int, val cents: Double)

private fun sampleHosts(): List<HostUsage> {
  val now = System.currentTimeMillis()
  val end = LocalDate.of(2027, 1, 1)
  fun quota(label: String, left: Int, minutes: Long, length: Long) =
    QuotaWindow(label, label, label, 100.0 - left, Timestamp(now + minutes * 60_000 + 30_000), length)
  fun account(id: String, driver: String, name: String, vararg windows: QuotaWindow) =
    UsageAccount(id, driver, ProviderLimits(Timestamp(now), windows.toList()), displayName = name)
  return computers.keys.mapIndexed { index, id ->
    val providers = listOf(SampleProvider("codex", 0, 592000, .00048), SampleProvider("claudeAgent", 1, 435000, .00085),
      if (index == 1) SampleProvider("opencode", 4, 76000, 0.0) else SampleProvider("antigravity", 5, 221000, .00021))
    val buckets = providers.flatMap { provider ->
      (0..29).mapNotNull { day ->
        val seed = (provider.seed + 5) * 973 + (index + 7) * 233 + day * 73
        val ratio = abs(sin(seed.toDouble()) * 33) % 1
        if (ratio < .18 || day % 17 == 11) return@mapNotNull null
        val tokens = (provider.scale * ratio).roundToLong()
        val totals = UsageTotals(TokenTotals(tokens), (tokens * provider.cents).roundToLong() / 100.0,
          records = 1, unpricedRecords = if (provider.cents == 0.0) 1 else 0)
        UsageBucket(end.minusDays(day.toLong()).toString(), null, UsageModel(provider.driver, provider.driver), null,
          totals, "modelPriced", 1 + (6 * ratio).toLong(), null)
      }
    }
    val sources = providers.map { provider ->
      UsageSource(provider.driver, id.value, "sample", "preview", null, "ok",
        buckets.filter { it.model.provider == provider.driver }.sumOf { it.sessions }, false)
    }
    val accounts = buildList {
      add(account("codex-$index", "codex", if (index == 0) "Personal" else "Work",
        quota("5 hours", 40 + index * 10, 103L + index * 60, 300),
        quota("Weekly", 66 + index * 6, 6240L + index * 3240, 10080)))
      if (index == 0) add(account("claude", "claudeAgent", "Personal",
        quota("5 hours", 73, 220, 300), quota("Weekly", 89, 1296, 10080), quota("Weekly · Sonnet only", 84, 1296, 10080)))
      if (index == 1) add(account("grok", "grok", "Personal", quota("Monthly", 78, 25920, 43200)))
    }
    HostUsage(id, UsageStatus.Online, UsageSnapshot(accounts, UsageSummary(6, Timestamp(now),
      UsageRange(end.minusDays(29).toString(), end.toString(), "UTC"), buckets, sources)))
  }
}
