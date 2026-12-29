package dev.deepu.fast.app.picker

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.*
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class Page { Models, Effort, Permissions }

private data class RowModel(val provider: ProviderFacts, val row: ModelFacts) {
  val key = ModelFavorite(provider.instanceId, row.slug)
}

@Composable
internal fun ModelPicker(
  core: T3Core,
  environment: EnvironmentId,
  project: ProjectId?,
  root: String?,
  current: RunSettings,
  onClose: () -> Unit,
  live: Boolean = false,
  threadSession: SessionIdentity? = null,
  onApply: suspend (HostTools, RunSettings, RunSettings, HostFacts) -> SwitchResult,
) {
  val stage by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
  if (!stage.isAtLeast(Lifecycle.State.STARTED)) return
  val shell = core.shell(environment)
  val session = shell?.let { flow ->
    val confirmed by remember(flow) { flow.map { it.confirmedSession }.distinctUntilChanged() }.collectAsStateWithLifecycle(flow.value.confirmedSession)
    confirmed
  }
  var refresh by remember { mutableIntStateOf(0) }
  key(environment, project, root, session, refresh) {
    val tools = remember { core.tools(environment) }
    DisposableEffect(tools) { onDispose { tools.close() } }
    var facts by remember { mutableStateOf<HostFacts?>(null) }
    var issue by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf(current) }
    var target by remember { mutableStateOf(current) }
    val scope = rememberCoroutineScope()
    val available = session != null && tools.identity === session && (!live || session === threadSession)
    LaunchedEffect(tools, available) {
      if (!available) return@LaunchedEffect
      when (val reply = tools.config()) {
        is ToolResult.Ok -> if (reply.value.facts.confirmedSession === tools.identity) facts = reply.value.facts
        else -> issue = PickerWords.failure(reply)
      }
    }
    val catalog = facts
    val providers = remember(catalog, project) { catalog?.providersIn(project).orEmpty() }
    val provider = providers.provider(target.model)
    val folder = root ?: catalog?.scratchRoot?.takeUnless { live }
    var limits by remember(provider?.instanceId, folder) { mutableStateOf<List<RuntimeLimit>?>(null) }
    LaunchedEffect(tools, provider?.instanceId, folder) {
      if (provider == null || !provider.usable || folder.isNullOrBlank()) return@LaunchedEffect
      when (val reply = tools.runtimeLimits(provider.instanceId, folder)) {
        is ToolResult.Ok -> limits = reply.value
        ToolResult.Unsupported -> limits = emptyList()
        else -> issue = PickerWords.failure(reply)
      }
    }
    val modes = runtimeChoices(provider, catalog?.maxRuntime, limits.orEmpty())
    val drift = current != base && !applying
    val ready = available && !applying && !writing && catalog != null
    val selected = target.model
    val valid = ready && !drift && provider?.usable == true && selected != null && provider.modelFor(selected.model) != null &&
      limits != null && target.runtime in modes
    val message = when {
      !available -> PickerWords.DISCONNECTED
      applying -> PickerWords.SAVING
      drift && live -> PickerWords.winner(current.model?.model, current.runtime)
      issue != null -> issue
      drift -> PickerWords.CHANGED
      catalog == null -> PickerWords.LOADING
      folder.isNullOrBlank() -> PickerWords.DISCONNECTED
      limits != null && modes.isEmpty() -> PickerWords.NO_MODES
      limits != null && target.runtime !in modes -> limits?.firstOrNull { it.mode == target.runtime }?.reason ?: PickerWords.CHECK
      live -> PickerWords.NEXT_TURN
      else -> null
    }
    val close = { if (!applying) onClose() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
      Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = close).clearAndSetSemantics {})
        PickerBody(
          providers, catalog?.favoriteRows().orEmpty(), target, if (limits == null) emptyList() else modes, message, live, ready, valid,
          onPick = { target = it; issue = null },
          onFavorite = { item, add ->
            if (catalog != null && !writing) {
              writing = true
              scope.launch {
                val initial = if (catalog.favorites == null) emptyList<ModelFavorite>() else null
                when (val reply = tools.setFavorite(item, add, initial, catalog)) {
                  is ToolResult.Ok -> {
                    facts = catalog.copy(favorites = reply.value)
                    issue = null
                  }
                  else -> issue = PickerWords.failure(reply)
                }
                writing = false
              }
            }
          },
          onRefresh = { if (!writing && !applying) refresh++ },
          onClose = close,
          onApply = {
            if (valid && !applying) {
              applying = true
              scope.launch {
                val result = onApply(tools, base, target, catalog)
                issue = PickerWords.issue(result)
                applying = false
                if (result.issue == null) onClose()
                else if (result.modelApplied) base = base.copy(model = target.model)
              }
            }
          },
        )
      }
    }
  }
}

@Composable
private fun PickerBody(
  providers: List<ProviderFacts>,
  favorites: Set<ModelFavorite>,
  target: RunSettings,
  modes: List<RuntimeMode>,
  message: String?,
  live: Boolean,
  ready: Boolean,
  valid: Boolean,
  onPick: (RunSettings) -> Unit,
  onFavorite: (ModelFavorite, Boolean) -> Unit,
  onRefresh: () -> Unit,
  onClose: () -> Unit,
  onApply: () -> Unit,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val shape = theme.radius.cardShape
  val pick = target.model
  val active = providers.provider(pick)
  val row = pick?.let { active?.modelFor(it.model) }
  val effort = row?.effort()
  var page by remember { mutableStateOf(Page.Models) }
  var tab by remember(providers) { mutableStateOf(active?.instanceId ?: providers.firstOrNull { it.usable }?.instanceId) }
  val rows = remember(providers, favorites, tab) {
    providers.flatMap { provider ->
      if (tab != null && provider.instanceId != tab) emptyList()
      else provider.visibleModels().map { RowModel(provider, it) }.filter { tab != null || it.key in favorites }
    }
  }
  Column(
    Modifier.padding(theme.space.cardGap).widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().height(496.dp)
      .background(colors.card, shape).border(theme.size.hairline, colors.border, shape)
      .padding(theme.space.unit * 2).semantics { paneTitle = PickerWords.MODEL },
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
        Tab(Star, PickerWords.FAVORITES, tab == null) { tab = null; page = Page.Models }
        for (provider in providers) {
          val peers = providers.filter { it.driver == provider.driver }
          val label = if (peers.size == 1) provider.label else "${provider.label}, ${provider.instanceId}"
          Tab(providerIcon(provider.driver), label, tab == provider.instanceId, if (peers.size > 1) peers.indexOf(provider) + 1 else null) {
            tab = provider.instanceId
            page = Page.Models
          }
        }
      }
      IconButton(Refresh, PickerWords.REFRESH, onRefresh, tint = colors.foregroundMuted)
      IconButton(Glyphs.Close, PickerWords.CLOSE, onClose, tint = colors.foregroundMuted)
    }
    val group = providers.firstOrNull { it.instanceId == tab }
    val label = when {
      group == null -> null
      !group.usable -> group.unavailableReason ?: PickerWords.UNAVAILABLE
      providers.count { it.driver == group.driver } > 1 -> group.label
      else -> null
    }
    key(page, tab) {
      LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
        if (page == Page.Models && label != null) item { Hint(label) }
        when (page) {
          Page.Models -> {
            if (rows.isEmpty() && ready) item { Hint(if (tab == null) PickerWords.EMPTY else PickerWords.NONE) }
            items(rows, key = { "${it.provider.instanceId.length}:${it.provider.instanceId}${it.row.slug}" }) { item ->
              val favorite = item.key in favorites
              val selected = item.provider == active && item.row == row
              val name = item.row.shortLabel ?: item.row.label
              Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.background(if (selected) colors.cardAlt else colors.card, theme.radius.buttonShape)) {
                Option(name, selected, ready && item.provider.usable, Modifier.weight(1f), providerIcon(item.provider.driver)) {
                  onPick(target.copy(model = item.provider.pick(item.row, pick)))
                }
                IconButton(if (favorite) FilledStar else Star, PickerWords.star(name, favorite), { onFavorite(item.key, !favorite) },
                  enabled = ready, tint = if (favorite) colors.foreground else colors.foregroundMuted)
              }
            }
          }
          Page.Effort -> if (effort != null) {
            items(effort.options) { choice ->
              Option(choice.label, choice.label == pick.effortLabel(row), ready) {
                onPick(target.copy(model = pick.withEffort(row, choice.id)))
                page = Page.Models
              }
            }
          }
          Page.Permissions -> items(modes) { mode ->
            Option(PickerWords.access(mode), mode == target.runtime, ready) {
              onPick(target.copy(runtime = mode))
              page = Page.Models
            }
          }
        }
      }
    }
    if (message != null) Hint(message)
    Spacer(Modifier.fillMaxWidth().height(theme.size.hairline).background(colors.border))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      if (effort != null) Footer(PickerWords.EFFORT, pick?.effortLabel(row) ?: PickerWords.DEFAULT, page == Page.Effort, ready, Modifier.weight(1f)) {
        page = if (page == Page.Effort) Page.Models else Page.Effort
      }
      Footer(PickerWords.PERMISSIONS, PickerWords.access(target.runtime), page == Page.Permissions, ready && modes.isNotEmpty(), Modifier.weight(1f)) {
        page = if (page == Page.Permissions) Page.Models else Page.Permissions
      }
      Pressable(onApply, Modifier.heightIn(min = theme.size.touch).background(colors.cardAlt, theme.radius.buttonShape).padding(horizontal = theme.space.cardPad), enabled = valid) {
        Txt(PickerWords.APPLY, theme.type.footnoteBold, colors.foreground, Modifier.semantics { if (live) contentDescription = PickerWords.NEXT }, maxLines = 1)
      }
    }
  }
}

@Composable
private fun Hint(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(Fast.space.cardGap).semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 3)
}

@Composable
private fun Tab(icon: Glyph, label: String, chosen: Boolean, number: Int? = null, onClick: () -> Unit) {
  val theme = Fast.theme
  Box(
    Modifier.size(theme.size.touch).background(if (chosen) theme.colors.cardAlt else theme.colors.card, theme.radius.buttonShape)
      .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = onClick)
      .semantics { selected = chosen; contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    Icon(icon, if (chosen) theme.colors.foreground else theme.colors.foregroundMuted, theme.size.icon)
    if (number != null) Txt(number.toString(), theme.type.micro, theme.colors.foreground, Modifier.align(Alignment.BottomEnd))
  }
}

@Composable
private fun Option(label: String, chosen: Boolean, enabled: Boolean, modifier: Modifier = Modifier, icon: Glyph? = null, onClick: () -> Unit) {
  val theme = Fast.theme
  Pressable(onClick, modifier.fillMaxWidth().heightIn(min = theme.size.touch).semantics { selected = chosen }, enabled) {
    Row(Modifier.fillMaxWidth().padding(horizontal = theme.space.cardGap), horizontalArrangement = Arrangement.spacedBy(theme.space.iconTextGap), verticalAlignment = Alignment.CenterVertically) {
      if (icon != null) Icon(icon, theme.colors.foregroundMuted, theme.size.icon)
      Txt(label, theme.type.footnoteMedium, theme.colors.foreground, Modifier.weight(1f), maxLines = 2)
      if (chosen) Icon(Glyphs.Check, theme.colors.foreground, theme.size.iconSmall)
    }
  }
}

@Composable
private fun Footer(title: String, value: String, chosen: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
  val theme = Fast.theme
  Pressable(onClick, modifier.heightIn(min = theme.size.touch).background(if (chosen) theme.colors.cardAlt else theme.colors.card, theme.radius.buttonShape).padding(theme.space.unit), enabled) {
    Column {
      Txt(title, theme.type.label, theme.colors.foregroundMuted, maxLines = 1)
      Txt(value, theme.type.footnoteMedium, theme.colors.foreground, maxLines = 1)
    }
  }
}

private const val StarPath = "M12 3l2.9 5.9 6.5 .9 -4.7 4.6 1.1 6.5 -5.8 -3 -5.8 3 1.1 -6.5 -4.7 -4.6 6.5 -.9z"
private val Star = Glyph(StarPath)
private val FilledStar = Glyph(StarPath, filled = true)
private val Refresh = Glyph("M20 11a8 8 0 1 0 -2 6 M20 4v7h-7")
private val Claude = Glyph("M12 3v18 M3 12h18 M5.6 5.6l12.8 12.8 M5.6 18.4l12.8 -12.8 M8 4l8 16 M4 8l16 8 M4 16l16 -8 M8 20l8 -16")
private val Cursor = Glyph("M12 3l9 5v9l-9 5 -9 -5v-9z M3 8l9 5 9 -5 M12 13v9 M3 8l9 14")
private val Orbit = Glyph("M3 19c4 -1 5 -14 9 -14c4 0 5 13 9 14 M8 15l4 -5 4 5")

private fun providerIcon(driver: String) = when (driver) {
  "claudeAgent", "claude" -> Claude
  "codex" -> Glyphs.Terminal
  "antigravity" -> Orbit
  "cursor" -> Cursor
  "opencode" -> Glyphs.Stop
  "gemini" -> Glyphs.Sparkle
  else -> Glyphs.Robot
}
