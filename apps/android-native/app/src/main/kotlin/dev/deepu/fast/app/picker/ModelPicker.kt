package dev.deepu.fast.app.picker

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import dev.deepu.fast.app.design.FastGeometry as G
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.*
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

internal val OptionShape = PanelShape(19.dp)

internal fun ModelFacts.shortName(provider: ProviderFacts): String {
  val name = (shortLabel ?: label).substringAfterLast('/')
  val prefix = listOf(provider.label, provider.driver, "Claude").firstOrNull {
    name.startsWith("$it ", true) || name.startsWith("$it-", true)
  } ?: return name
  return name.drop(prefix.length + 1).ifBlank { name }
}

private val pickerCardShape = PanelShape(30.dp)

@Immutable
private data class RowModel(val provider: ProviderFacts, val row: ModelFacts) {
  val key = ModelFavorite(provider.instanceId, row.slug)
  val id = "${provider.instanceId.length}:${provider.instanceId}${row.slug}"
  val name = row.shortName(provider)
  val search = (listOf(name, provider.label, provider.instanceId, row.label, row.slug) + row.aliases).joinToString("\n").lowercase()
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
  running: Boolean = false,
  threadSession: SessionIdentity? = null,
  queued: Boolean = false,
  onApply: suspend (HostTools, RunSettings, RunSettings, HostFacts) -> SwitchResult,
) {
  val stage by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
  if (!stage.isAtLeast(Lifecycle.State.STARTED)) return
  val focus = LocalFocusManager.current
  val keyboard = LocalSoftwareKeyboardController.current
  LaunchedEffect(Unit) {
    focus.clearFocus(force = true)
    keyboard?.hide()
  }
  val shell = core.shell(environment)
  val session = shell?.let { flow ->
    val confirmed by remember(flow) { flow.map { it.confirmedSession }.distinctUntilChanged() }.collectAsStateWithLifecycle(flow.value.confirmedSession)
    confirmed
  }
  var refresh by remember { mutableIntStateOf(0) }
  var closing by remember { mutableStateOf(false) }
  val finish by rememberUpdatedState(onClose)
  val (dismiss, body) = key(environment, project, root, session, refresh) {
    var applying by remember { mutableStateOf(false) }
    var closeAfterSave by remember { mutableStateOf(false) }
    val tools = remember { core.tools(environment) }
    DisposableEffect(tools) { onDispose { tools.close() } }
    var facts by remember { mutableStateOf(core.facts.value[environment]) }
    var issue by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<RunSettings?>(null) }
    var writing by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf(current) }
    val target = pending ?: base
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
    var limitsReply by remember(provider?.instanceId, folder) { mutableStateOf<ToolResult<List<RuntimeLimit>>?>(null) }
    LaunchedEffect(tools, available, provider?.instanceId, folder) {
      if (!available || provider == null || !provider.usable || folder.isNullOrBlank()) return@LaunchedEffect
      limitsReply = tools.runtimeLimits(provider.instanceId, folder)
    }
    val limits = when (val reply = limitsReply) {
      is ToolResult.Ok -> reply.value
      ToolResult.Unsupported -> emptyList()
      else -> null
    }
    val modes = if (limits == null) emptyList() else runtimeChoices(provider, catalog?.maxRuntime, limits)
    val drift = current != base && !applying
    val ready = available && !closing && !applying && !writing && !drift && catalog != null && catalog.confirmedSession === session
    val selected = target.model
    val blocked = running && selected?.instanceId != base.model?.instanceId
    val validModel = provider?.usable == true && selected != null && provider.modelFor(selected.model) != null
    val invalid = !available || drift || blocked || folder.isNullOrBlank() || !validModel ||
      (limitsReply != null && target.runtime !in modes)
    val close = {
      if (applying || (pending != null && !invalid)) closeAfterSave = true
      else closing = true
    }
    fun cancel() {
      if (!applying) {
        pending = null
        closing = true
      }
    }
    val request = pending
    LaunchedEffect(request, limits, available, writing, blocked) {
      if (request == null || pending != request || closing || !ready || invalid || limits == null) return@LaunchedEffect
      applying = true
      try {
        val result = onApply(tools, base, request, catalog)
        issue = PickerWords.issue(result)
        if (result.issue == null) {
          base = request
          if (closeAfterSave) closing = true
        } else if (result.modelApplied) base = base.copy(model = request.model)
        closeAfterSave = false
        pending = null
      } finally {
        applying = false
      }
    }
    val message = when {
      !available -> PickerWords.DISCONNECTED
      applying -> PickerWords.SAVING
      drift && live -> PickerWords.winner(current.model?.model, current.runtime)
      issue != null -> issue
      drift -> PickerWords.CHANGED
      catalog == null -> PickerWords.LOADING
      folder.isNullOrBlank() -> PickerWords.DISCONNECTED
      blocked -> PickerWords.BUSY
      limits == null && limitsReply != null -> limitsReply?.let(PickerWords::failure)
      limits != null && modes.isEmpty() -> PickerWords.NO_MODES
      limits != null && target.runtime !in modes -> limits.firstOrNull { it.mode == target.runtime }?.reason ?: PickerWords.CHECK
      pending != null -> PickerWords.CHECKING
      queued -> "Applies only to this queued message."
      live -> PickerWords.NEXT_TURN
      else -> null
    }
    close to @Composable {
      PickerBody(
        providers, remember(catalog) { catalog?.favoriteRows().orEmpty() }, target,
        modes, message, ready, confirmed = base, running = running, queued = queued,
        onCancel = if (pending == null || applying) null else ::cancel,
        onPick = {
          if (ready && !applying && it != target) {
            pending = it.takeUnless { it == base }
            if (pending == null) closeAfterSave = false
            issue = null
          }
        },
        onFavorite = { item, add ->
          if (ready && pending == null && !writing && !applying) {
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
        onRefresh = { if (pending == null && !writing && !applying) refresh++ },
        onClose = close,
      )
    }
  }
  PickerWindow(closing, dismiss, finish, body)
}

@Composable
internal fun PickerBody(
  providers: List<ProviderFacts>,
  favorites: Set<ModelFavorite>,
  target: RunSettings,
  modes: List<RuntimeMode>,
  message: String?,
  ready: Boolean,
  onPick: (RunSettings) -> Unit,
  onFavorite: (ModelFavorite, Boolean) -> Unit,
  onRefresh: () -> Unit,
  onClose: () -> Unit,
  confirmed: RunSettings = target,
  running: Boolean = false,
  onCancel: (() -> Unit)? = null,
  queued: Boolean = false,
  initialOptions: Boolean = false,
) {
  val colors = Fast.colors
  val providers = remember(providers) { providers.filter { it.enabled } }
  val pick = target.model
  val active = providers.provider(pick)
  val selected = pick?.let { active?.modelFor(it.model) }
  val all = remember(providers) { providers.flatMap { provider -> provider.visibleModels().map { RowModel(provider, it) } } }
  val tabs = remember(providers) { listOf(null) + providers.map { it.instanceId } }
  val scope = rememberCoroutineScope()
  val motion = remember(tabs) {
    val favorite = selected != null && active != null && ModelFavorite(active.instanceId, selected.slug) in favorites
    val initial = if (favorite) null else active?.instanceId ?: providers.firstOrNull { it.usable }?.instanceId
    ProviderMotion(scope, tabs.lastIndex, tabs.indexOf(initial).coerceAtLeast(0))
  }
  val tab = tabs[motion.index]
  val positions = rememberSaveableStateHolder()
  val rail = rememberScrollState()
  var settings by remember { mutableStateOf(initialOptions) }
  BackHandler(settings) { settings = false }
  val group = providers.firstOrNull { it.instanceId == tab }
  val peers = remember(providers) { providers.groupBy { it.driver } }
  var query by remember { mutableStateOf("") }
  var searching by remember { mutableStateOf(false) }
  val term = query.trim().lowercase()
  val focus = LocalFocusManager.current
  fun browse(id: String?) {
    focus.clearFocus()
    searching = false
    query = ""
    motion.select(tabs.indexOf(id))
  }
  val confirmedProvider = providers.provider(confirmed.model)
  val checked = confirmed.model?.let { confirmedProvider?.modelFor(it.model) }
  val pending = if (target == confirmed || selected == null) null else ModelFavorite(pick.instanceId, selected.slug)
  val options = remember(pick, selected, active) {
    if (selected != null && active != null) pick.explicitOptions(selected, active.driver) else emptyList()
  }
  val descriptors = remember(selected, active) {
    val allOptions = selected?.descriptors.orEmpty()
    val tier = active?.driver == "codex" && allOptions.any { it.id == "serviceTier" && it.options.isNotEmpty() }
    allOptions.filterNot { tier && it.id == "fastMode" || it.type == OptionType.Select && it.options.isEmpty() }
  }
  fun RowModel.visible(id: String?) = when {
    term.isNotEmpty() -> term in search
    id == null -> key in favorites
    else -> provider.instanceId == id
  }
  val restricted = running && all.any { it.visible(tab) && it.provider != confirmedProvider && it.provider.usable }
  val note = when {
    message != null && message != PickerWords.NEXT_TURN -> message
    restricted -> PickerWords.SAME_PROVIDER
    group != null && !group.usable -> group.unavailableReason ?: PickerWords.UNAVAILABLE
    else -> null
  }
  val card = Modifier.fillMaxWidth().glassSurface(GlassStyle.Panel, 30.dp).clip(pickerCardShape)
    .modalBarrier().semantics { paneTitle = PickerWords.MODEL }
    .padding(G.pickerPadding)
  if (providers.isEmpty()) {
    Row(card.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.weight(1f)) { Hint(note ?: PickerWords.NONE) }
      IconButton(Refresh, PickerWords.REFRESH, onRefresh, Modifier.size(44.dp))
    }
    return
  }
  val keyboard = LocalSoftwareKeyboardController.current
  val showSettings = remember(focus, keyboard) {
    {
      focus.clearFocus()
      keyboard?.hide()
      settings = true
    }
  }
  val currentTarget by rememberUpdatedState(target)
  val currentConfirmed by rememberUpdatedState(confirmed)
  val currentActive by rememberUpdatedState(active)
  val currentSelected by rememberUpdatedState(selected)
  val currentPick by rememberUpdatedState(pick)
  val currentOptions by rememberUpdatedState(options)
  val currentOnPick by rememberUpdatedState(onPick)
  val currentOnFavorite by rememberUpdatedState(onFavorite)
  val starModel: (ModelFavorite, Boolean) -> Unit = remember {
    { key, add -> currentOnFavorite(key, add) }
  }
  val selectModel: (RowModel, Boolean) -> Unit = remember(focus) {
    { model, chosen ->
      focus.clearFocus()
      if (model.provider != currentActive || model.row != currentSelected) {
        val next = if (chosen) currentConfirmed.model else model.provider.pick(model.row, currentPick?.copy(options = currentOptions))
        currentOnPick(currentTarget.copy(model = next))
      }
    }
  }
  val density = LocalDensity.current
  val rowHeight = maxOf(G.pickerRowHeight, with(density) { Fast.type.body.lineHeight.toDp() + 8.dp })
  val containerPx = LocalWindowInfo.current.containerSize.height
  val baseHeight = if (containerPx > 0) with(density) { containerPx.toDp() } else LocalConfiguration.current.screenHeightDp.dp
  val ime = WindowInsets.ime
  val bars = WindowInsets.systemBars
  val layer = LocalPickerLayer.current
  val roomForOptions by remember(density, layer, baseHeight, rowHeight, ime, bars) {
    derivedStateOf {
      val end = layer?.composerTop ?: with(density) { baseHeight.roundToPx() } - maxOf(ime.getBottom(density), bars.getBottom(density))
      end - bars.getTop(density) >= with(density) { (148.dp + rowHeight).roundToPx() }
    }
  }
  val pin = roomForOptions && term.isEmpty()
  Column(card) {
    if (settings) {
      Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.heightIn(min = 44.dp).clip(OptionShape)
          .fastClickable(FastPressFeedback.Row) { settings = false }.padding(end = 12.dp),
          verticalAlignment = Alignment.CenterVertically) {
          Icon(Glyphs.ChevronLeft, colors.foreground, 21.dp)
          Txt("Models", Fast.type.bodyMedium, colors.foreground)
        }
        Txt(selected?.label ?: pick?.model ?: PickerWords.MODEL, Fast.type.footnoteMedium, colors.glassMuted,
          Modifier.weight(1f), maxLines = 2)
        if (onCancel != null) IconButton(Glyphs.ArrowBackUp, PickerWords.CANCEL, onCancel, Modifier.size(44.dp))
      }
      Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        if (note != null) Hint(note)
        PickerOptions(target, descriptors, options, modes, ready, queued, onPick)
      }
      return
    }
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
      if (!searching) {
        Box(Modifier.weight(1f).horizontalScroll(rail), contentAlignment = Alignment.CenterStart) {
          val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
          Spacer(Modifier.size(48.dp, 36.dp).graphicsLayer {
            val index = motion.position
            translationX = sign * index.coerceIn(0f, tabs.lastIndex.toFloat()) * 48.dp.toPx()
          }.background(colors.choice, CircleShape))
          Row {
            key("favorites") {
              Tab(PickerWords.FAVORITES, tab == null, { browse(null) }) {
                Icon(FilledStar, colors.foreground, 17.dp)
              }
            }
            for (provider in providers) key(provider.instanceId) {
              val siblings = peers.getValue(provider.driver)
              val multiple = siblings.size > 1
              val label = if (multiple) "${provider.label}, ${provider.instanceId}" else provider.label
              Tab(label, provider == group, { browse(provider.instanceId) }) {
                ProviderMark(provider.driver, size = 19.dp, account = if (multiple) (siblings.indexOf(provider) + 1).toString() else null)
              }
            }
          }
        }
      }
      if (!pin) IconButton(Sliders, PickerWords.OPTIONS, showSettings, Modifier.size(44.dp))
      if (searching) {
        val searchFocus = remember { FocusRequester() }
        LaunchedEffect(searchFocus) { searchFocus.requestFocus() }
        ValueField(
          query, { query = it }, textStyle = Fast.theme.composerTextStyle,
          cursorBrush = Fast.theme.cursorBrush,
          modifier = Modifier.weight(1f).height(44.dp).clip(OptionShape).background(colors.choice)
            .focusRequester(searchFocus).semantics { contentDescription = PickerWords.SEARCH },
          decorator = { inner ->
            Row(verticalAlignment = Alignment.CenterVertically) {
              Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { Icon(Glyphs.Search, colors.glassMuted, 21.dp) }
              Box(Modifier.weight(1f)) {
                if (query.isEmpty()) Txt(PickerWords.SEARCH, Fast.type.body, colors.foregroundMuted, maxLines = 1)
                inner()
              }
            }
          },
        )
        IconButton(Glyphs.Close, PickerWords.CLEAR, { browse(tab) }, Modifier.size(44.dp), iconSize = 18.dp)
      } else {
        IconButton(Glyphs.Search, PickerWords.SEARCH, { searching = true }, Modifier.size(44.dp), iconSize = 21.dp)
      }
      if (onCancel != null) IconButton(Glyphs.ArrowBackUp, PickerWords.CANCEL, onCancel, Modifier.size(44.dp))
      else if (note != null && !restricted) IconButton(Refresh, PickerWords.REFRESH, onRefresh, Modifier.size(44.dp), enabled = pending == null)
    }
    if (note != null) Txt(note, Fast.type.meta, colors.glassMuted,
      Modifier.padding(horizontal = 10.dp, vertical = 3.dp).semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 2)
    Spacer(Modifier.height(8.dp))
    ProviderPages(tabs, motion, searching, positions, Modifier.fillMaxWidth().weight(1f, fill = false)) { id ->
      val rows = remember(all, id, favorites, term) { all.filter { it.visible(id) } }
      val list = key(term) { rememberLazyListState() }
      val listSize = if (rows.size > 5) Modifier.heightIn(max = rowHeight * 5) else Modifier
      LazyColumn(Modifier.fillMaxWidth().then(listSize), state = list) {
        items(rows.size, key = { rows[it].id }, contentType = { "model" }) { index ->
          val model = rows[index]
          val chosen = confirmedProvider == model.provider && checked == model.row
          val favorite = model.key in favorites
          val allowed = model.provider.usable && (!running || confirmedProvider == model.provider)
          ModelRow(model, chosen, favorite, model.key == pending, ready && allowed, ready && pending == null, starModel, selectModel)
        }
        if (rows.isEmpty()) item(key = "empty", contentType = "hint") {
          Hint(when { !ready -> PickerWords.LOADING; term.isNotEmpty() -> PickerWords.NO_RESULTS; id == null -> PickerWords.EMPTY; else -> PickerWords.NONE })
        }
      }
    }
    if (pin) {
      Spacer(Modifier.height(8.dp))
      PickerFooter(target, selected?.effort(), options, modes, ready, queued, onPick, showSettings)
    }
  }
}

@Composable
internal fun Modifier.pickerChoice(chosen: Boolean, enabled: Boolean, pick: () -> Unit): Modifier {
  val base = clip(OptionShape).semantics { selected = chosen }
  return (if (chosen) base.background(Fast.colors.choice) else base)
    .fastClickable(FastPressFeedback.Row, enabled, pick)
}

@Composable
private fun ModelRow(
  model: RowModel, chosen: Boolean, favorite: Boolean, pending: Boolean, enabled: Boolean,
  canStar: Boolean, onStar: (ModelFavorite, Boolean) -> Unit, onSelect: (RowModel, Boolean) -> Unit,
) {
  val colors = Fast.colors
  val pick = remember(model, chosen, onSelect) { { onSelect(model, chosen) } }
  val star = remember(model.key, favorite, onStar) { { onStar(model.key, !favorite) } }
  Row(Modifier.fillMaxWidth().pickerChoice(chosen, enabled, pick),
    verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).heightIn(min = G.pickerRowHeight).padding(start = 11.dp),
      Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
      ProviderMark(model.provider.driver, size = 20.dp)
      Row(Modifier.weight(1f), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f, false)) {
          Txt(model.name, if (chosen) Fast.type.bodyMedium else Fast.type.body,
            if (enabled || chosen) colors.foreground else colors.foregroundMuted, maxLines = 2)
          if (favorite && model.provider.driver == "opencode") Txt(model.provider.label, Fast.type.caption, colors.glassMuted, maxLines = 1)
        }
        if (model.row.isLegacy) Txt(PickerWords.LEGACY, Fast.type.caption, colors.glassMuted)
      }
      if (pending) Txt(PickerWords.PENDING, Fast.type.caption, colors.glassMuted)
      else if (chosen) Icon(Glyphs.Check, colors.foreground, 20.dp)
    }
    Box(Modifier.size(44.dp).clip(CircleShape)
      .semantics { contentDescription = PickerWords.star(model.name, favorite); selected = favorite }
      .fastClickable(FastPressFeedback.Circle, canStar, star), contentAlignment = Alignment.Center) {
      Icon(if (favorite) FilledStar else Star, colors.glassMuted, 19.dp)
    }
  }
}

@Composable
private fun Tab(label: String, chosen: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
  val reveal = remember { BringIntoViewRequester() }
  LaunchedEffect(chosen, label) { if (chosen) reveal.bringIntoView() }
  Box(Modifier.size(48.dp, 44.dp).bringIntoViewRequester(reveal).clip(CircleShape)
    .clickable(interactionSource = null, indication = FastPressFeedback.Circle, role = Role.Tab, onClick = onClick)
    .semantics { selected = chosen; contentDescription = label }, contentAlignment = Alignment.Center) { content() }
}

@Composable
@NonRestartableComposable
private fun Hint(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 3)
}

internal fun ModelPick.explicitOptions(row: ModelFacts, driver: String): List<ModelOption> {
  val saved = options ?: return emptyList()
  val tier = if (driver == "codex") row.descriptors.firstOrNull { it.id == "serviceTier" && it.type == OptionType.Select } else null
  val choices = saved.associate { it.id to it.value }
  return row.descriptors.mapNotNull { descriptor ->
    if (tier != null && descriptor.id == "fastMode") return@mapNotNull null
    val value = choices[descriptor.id]
    when (descriptor.type) {
      OptionType.Boolean -> (value as? OptionValue.Flag)?.let { ModelOption(descriptor.id, it) }
      OptionType.Select -> {
        val id = (value as? OptionValue.Text)?.text
        val fast = id == "priority" || id == "fast" || (id == null && choices["fastMode"] == OptionValue.Flag(true))
        val choice = descriptor.options.firstOrNull { it.id == id } ?: if (descriptor == tier && fast) {
          descriptor.options.firstOrNull { it.id == "fast" || it.id == "priority" }
            ?: descriptor.options.firstOrNull { it.label == "Fast" }
        } else null
        choice?.let { ModelOption(descriptor.id, OptionValue.Text(it.id)) }
      }
    }
  }
}

private const val StarPath = "M12 3l2.9 5.9 6.5 .9 -4.7 4.6 1.1 6.5 -5.8 -3 -5.8 3 1.1 -6.5 -4.7 -4.6 6.5 -.9z"
private val Star = Glyph(StarPath)
private val FilledStar = Glyph(StarPath, filled = true)
private val Refresh = Glyph("M20 11a8 8 0 1 0 -2 6 M20 4v7h-7")
