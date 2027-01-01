package dev.deepu.fast.app.picker

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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

private val OptionShape = RoundedCornerShape(19.dp)

internal fun ModelFacts.shortName(provider: ProviderFacts): String {
  val name = (shortLabel ?: label).substringAfterLast('/')
  val prefix = listOf(provider.label, provider.driver, "Claude").firstOrNull {
    name.startsWith("$it ", true) || name.startsWith("$it-", true)
  } ?: return name
  return name.drop(prefix.length + 1).ifBlank { name }
}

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
  val shell = core.shell(environment)
  val session = shell?.let { flow ->
    val confirmed by remember(flow) { flow.map { it.confirmedSession }.distinctUntilChanged() }.collectAsStateWithLifecycle(flow.value.confirmedSession)
    confirmed
  }
  var refresh by remember { mutableIntStateOf(0) }
  var closing by remember { mutableStateOf(false) }
  val finish by rememberUpdatedState(onClose)
  key(environment, project, root, session, refresh) {
    var applying by remember { mutableStateOf(false) }
    var closeAfterSave by remember { mutableStateOf(false) }
    val tools = remember { core.tools(environment) }
    DisposableEffect(tools) { onDispose { tools.close() } }
    var facts by remember { mutableStateOf<HostFacts?>(null) }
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
    LaunchedEffect(tools, provider?.instanceId, folder) {
      if (provider == null || !provider.usable || folder.isNullOrBlank()) return@LaunchedEffect
      limitsReply = tools.runtimeLimits(provider.instanceId, folder)
    }
    val limits = when (val reply = limitsReply) {
      is ToolResult.Ok -> reply.value
      ToolResult.Unsupported -> emptyList()
      else -> null
    }
    val modes = if (limits == null) emptyList() else runtimeChoices(provider, catalog?.maxRuntime, limits)
    val drift = current != base && !applying
    val ready = available && !closing && !applying && !writing && !drift && catalog != null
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
    FastSheet(!closing, close, Modifier.padding(12.dp).clip(RoundedCornerShape(31.dp))) {
      DisposableEffect(Unit) {
        onDispose { if (closing) finish() }
      }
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
) {
  val theme = Fast.theme
  val colors = theme.colors
  val pick = target.model
  val active = providers.provider(pick)
  val selected = pick?.let { active?.modelFor(it.model) }
  var tab by remember(providers) { mutableStateOf(active?.instanceId ?: providers.firstOrNull { it.usable }?.instanceId) }
  val group = providers.firstOrNull { it.instanceId == tab }
  var query by remember { mutableStateOf("") }
  val term = query.trim().lowercase()
  val all = remember(providers) { providers.flatMap { provider -> provider.visibleModels().map { RowModel(provider, it) } } }
  val rows = remember(all, group, favorites, term) {
    all.filter { when {
      term.isNotEmpty() -> term in it.search
      group == null -> it.key in favorites
      else -> it.provider == group
    } }
  }
  val tabs = remember(providers) { listOf(null) + providers.map { it.instanceId } }
  val positions = rememberSaveableStateHolder()
  fun browse(id: String?) {
    query = ""
    tab = id
  }
  val confirmedProvider = providers.provider(confirmed.model)
  val checked = confirmed.model?.let { confirmedProvider?.modelFor(it.model) }
  val pending = if (target == confirmed || selected == null) null else ModelFavorite(pick.instanceId, selected.slug)
  val restricted = running && rows.any { it.provider != confirmedProvider && it.provider.usable }
  val options = remember(pick, selected, active) {
    if (selected != null && active != null) pick.explicitOptions(selected, active.driver) else emptyList()
  }
  val title = if (group != active && pick != null) {
    "${PickerWords.OPTIONS} · ${selected?.shortLabel ?: selected?.label ?: pick.model}"
  } else PickerWords.OPTIONS
  val peersByDriver = remember(providers) { providers.groupBy { it.driver } }
  val focus = LocalFocusManager.current
  Row(
    Modifier.fillMaxWidth().heightIn(max = 568.dp).padding(horizontal = 10.dp).padding(bottom = 10.dp)
      .semantics { paneTitle = PickerWords.MODEL },
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      IconButton(Glyphs.Close, PickerWords.CLOSE, onClose, tint = colors.icon)
      Tab(PickerWords.FAVORITES, tab == null, { browse(null) }) {
        Icon(Star, if (tab == null) colors.primaryText else colors.icon, theme.size.icon)
      }
      for (provider in providers) {
        val peers = peersByDriver.getValue(provider.driver)
        val multiple = peers.size > 1
        val label = if (multiple) "${provider.label}, ${provider.instanceId}" else provider.label
        Tab(label, provider == group, { browse(provider.instanceId) }) {
          ProviderMark(provider.driver, account = if (multiple) (peers.indexOf(provider) + 1).toString() else null)
        }
      }
      if (onCancel != null) IconButton(Glyphs.ArrowBackUp, PickerWords.CANCEL, onCancel)
      else IconButton(Refresh, PickerWords.REFRESH, onRefresh, tint = colors.iconMuted, enabled = pending == null)
    }
    Spacer(Modifier.fillMaxHeight().width(theme.size.hairline).background(colors.border))
    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
      val compact = maxHeight < 360.dp
      val optionsHeight = if (compact) (maxHeight - theme.size.touch * 4).coerceIn(theme.size.touch, 88.dp) else maxHeight * 0.43f
      Column {
        ModelList(rows, favorites, group, confirmedProvider, checked, pending, running, compact,
          query, { query = it }, positions, { step -> browse(tabs[(tabs.indexOf(tab) + step).coerceIn(tabs.indices)]) },
          ready, onFavorite) {
          focus.clearFocus()
          val next = when {
            it.provider == active && it.row == selected -> return@ModelList
            it.provider == confirmedProvider && it.row == checked -> confirmed.model
            else -> it.provider.pick(it.row, pick?.copy(options = options))
          }
          onPick(target.copy(model = next))
        }
        if (restricted && (message == null || message == PickerWords.NEXT_TURN)) Hint(PickerWords.SAME_PROVIDER)
        else if (message != null && (!compact || message != PickerWords.NEXT_TURN)) Hint(message)
        Column(Modifier.fillMaxWidth().heightIn(max = optionsHeight).clip(OptionShape).background(colors.groupedCard).verticalScroll(rememberScrollState())) {
          val description = if (selected != null && active != null) pick.usageModes(selected, active.driver).label(selected.shortName(active)) else null
          Txt(title, theme.type.captionMedium, colors.foregroundMuted,
            Modifier.padding(start = 12.dp, top = 4.dp).semantics { if (description != null) contentDescription = description }, maxLines = 1)
          PermissionMenu(target, modes, !queued && ready && pick != null, onPick)
          if (selected != null) {
            for (descriptor in selected.descriptors) {
              if (descriptor.id == "fastMode" && active?.driver == "codex" && selected.descriptors.any { it.id == "serviceTier" }) continue
              if (descriptor.type == OptionType.Select && descriptor.options.isEmpty()) continue
              GroupedDivider()
              key(descriptor.id) {
                ProviderOption(descriptor, options, ready) { value ->
                  val other = options.filterNot { it.id == descriptor.id }
                  onPick(target.copy(model = pick.copy(options = other + ModelOption(descriptor.id, value))))
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ColumnScope.ModelList(
  rows: List<RowModel>,
  favorites: Set<ModelFavorite>,
  group: ProviderFacts?,
  active: ProviderFacts?,
  selected: ModelFacts?,
  pending: ModelFavorite?,
  running: Boolean,
  compact: Boolean,
  query: String,
  search: (String) -> Unit,
  positions: androidx.compose.runtime.saveable.SaveableStateHolder,
  swipe: (Int) -> Unit,
  ready: Boolean,
  onFavorite: (ModelFavorite, Boolean) -> Unit,
  onPick: (RowModel) -> Unit,
) {
  val theme = Fast.theme
  val colors = theme.colors
  Row(verticalAlignment = Alignment.CenterVertically) {
    Row(
      Modifier.fillMaxWidth().background(colors.groupedCard, OptionShape).padding(start = 12.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(Glyphs.Search, colors.iconMuted, 16.dp)
      BasicTextField(
        query, search, singleLine = true, textStyle = theme.type.footnote.copy(color = colors.foreground),
        cursorBrush = theme.cursorBrush,
        modifier = Modifier.weight(1f).heightIn(min = theme.size.touch).semantics { contentDescription = PickerWords.SEARCH },
        decorationBox = { inner ->
          Box(contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Txt(PickerWords.SEARCH, theme.type.footnote, colors.placeholder, maxLines = 1)
            inner()
          }
        },
      )
      if (query.isNotEmpty()) IconButton(Glyphs.Close, PickerWords.CLEAR, { search("") }, iconSize = 16.dp)
    }
  }
  val searching = query.isNotBlank()
  positions.SaveableStateProvider(if (searching) "search" else "tab:${group?.instanceId.orEmpty()}") {
    val list = rememberLazyListState()
    if (searching) LaunchedEffect(query) { list.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxWidth().weight(1f).horizontalSwipe(!searching, onStep = swipe),
      state = list, contentPadding = PaddingValues(vertical = 4.dp)) {
      if (!searching && group != null && (!compact || !group.usable)) item(key = "provider", contentType = "hint") {
        Hint(if (group.usable) group.label else group.unavailableReason ?: PickerWords.UNAVAILABLE)
      }
      items(rows.size, key = { rows[it].id }, contentType = { "model" }) { index ->
        val model = rows[index]
        val chosen = active == model.provider && selected == model.row
        val favorite = model.key in favorites
        val allowed = model.provider.usable && (!running || active == model.provider)
        Row(
          Modifier.fillMaxWidth().clip(OptionShape).background(if (chosen) colors.selectedRow else Color.Transparent),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Pressable({ onPick(model) }, Modifier.weight(1f).heightIn(min = theme.size.touch).semantics { this.selected = chosen }, ready && allowed) {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
              ProviderMark(model.provider.driver, size = 18.dp)
              Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Txt(model.name, theme.type.footnoteMedium, colors.foreground, maxLines = 2)
                if (model.row.isDefault || model.row.isLegacy) {
                  Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (model.row.isDefault) Badge(PickerWords.DEFAULT)
                    if (model.row.isLegacy) Badge(PickerWords.LEGACY)
                  }
                }
              }
              if (model.key == pending) Badge(PickerWords.PENDING)
              else if (chosen) Icon(Glyphs.Check, colors.foreground, theme.size.iconSmall)
            }
          }
          IconButton(if (favorite) FilledStar else Star, PickerWords.star(model.name, favorite), { onFavorite(model.key, !favorite) },
            enabled = ready && pending == null, tint = if (favorite) colors.primaryText else colors.iconMuted, iconSize = 18.dp)
        }
      }
      if (rows.isEmpty() && ready) item(key = "empty", contentType = "hint") {
        Hint(when {
          searching -> PickerWords.NO_RESULTS
          group == null -> PickerWords.EMPTY
          else -> PickerWords.NONE
        })
      }
    }
  }
}

@Composable
private fun Tab(label: String, chosen: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
  val colors = Fast.colors
  Box(
    Modifier.size(Fast.size.touch).clip(Fast.radius.fieldShape)
      .background(if (chosen) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
      .clickable(interactionSource = null, indication = FastPress, role = Role.Tab, onClick = onClick)
      .semantics { selected = chosen; contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    if (chosen) Spacer(Modifier.align(Alignment.CenterStart).size(3.dp, 20.dp).background(colors.primaryText, CircleShape))
    content()
  }
}

@Composable
private fun Hint(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 3)
}

@Composable
private fun Badge(title: String) {
  Txt(title, Fast.type.micro, Fast.colors.foregroundMuted, Modifier.background(Fast.colors.subtle, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp), maxLines = 1)
}

@Composable
private fun PermissionMenu(target: RunSettings, modes: List<RuntimeMode>, ready: Boolean, onPick: (RunSettings) -> Unit) {
  ChoiceMenu(PickerWords.PERMISSIONS, PickerWords.access(target.runtime), ready && modes.isNotEmpty()) { close ->
    for (mode in modes) FastMenuItem(PickerWords.access(mode), mode == target.runtime) {
      close()
      onPick(target.copy(runtime = mode))
    }
  }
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

@Composable
private fun ProviderOption(option: OptionDescriptor, options: List<ModelOption>, ready: Boolean, onChange: (OptionValue) -> Unit) {
  val value = options.lastOrNull { it.id == option.id }?.value ?: option.currentValue
  when (option.type) {
    OptionType.Boolean -> GroupedRow(option.label, trailing = {
      FastSwitch((value as? OptionValue.Flag)?.enabled == true, { onChange(OptionValue.Flag(it)) },
        Modifier.semantics { contentDescription = option.label }, enabled = ready)
    })
    OptionType.Select -> {
      val id = (value as? OptionValue.Text)?.text ?: option.options.firstOrNull { it.isDefault }?.id
      val label = option.options.firstOrNull { it.id == id }?.label ?: id ?: PickerWords.DEFAULT
      ChoiceMenu(option.label, label, ready) { close ->
        for (choice in option.options) FastMenuItem(choice.label, choice.id == id) {
          close()
          onChange(OptionValue.Text(choice.id))
        }
      }
    }
  }
}

@Composable
private fun ChoiceMenu(title: String, value: String, enabled: Boolean, items: @Composable ColumnScope.(() -> Unit) -> Unit) {
  var open by remember { mutableStateOf(false) }
  Box {
    Pressable({ open = true }, Modifier.fillMaxWidth().heightIn(min = Fast.size.touch), enabled) {
      Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Txt(title, Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f), maxLines = 2)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
          Txt(value, Fast.type.footnote, Fast.colors.foregroundMuted, maxLines = 2)
        }
        Icon(Glyphs.ChevronDown, Fast.colors.iconMuted, 14.dp)
      }
    }
    FastMenu(open && enabled, { open = false }) { items { open = false } }
  }
}

private const val StarPath = "M12 3l2.9 5.9 6.5 .9 -4.7 4.6 1.1 6.5 -5.8 -3 -5.8 3 1.1 -6.5 -4.7 -4.6 6.5 -.9z"
private val Star = Glyph(StarPath)
private val FilledStar = Glyph(StarPath, filled = true)
private val Refresh = Glyph("M20 11a8 8 0 1 0 -2 6 M20 4v7h-7")
