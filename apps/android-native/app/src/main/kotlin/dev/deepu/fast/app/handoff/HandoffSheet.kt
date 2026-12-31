package dev.deepu.fast.app.handoff

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.pair.PairScreen
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.handoff.*
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core

@Composable
fun HandoffSheet(core: T3Core, ref: ThreadRef, onDismiss: () -> Unit, onOpen: (ThreadRef) -> Unit) {
  key(core, ref) {
    val scope = rememberCoroutineScope()
    val controller = remember { core.handoff(scope, ref) }
    val state by controller.state.collectAsState()
    val destination = (state as? HandoffState.Moved)?.destination
    val environments = if (destination != null) core.environments.collectAsState().value else emptyList()
    val link = environments.find { it.id == destination?.environmentId }?.link
    var pairing by remember(destination, link == LinkStatus.Online) { mutableStateOf(false) }
    if (pairing && link != LinkStatus.Online) {
      val pairings = remember { Pairings(core, scope) }
      val close = {
        pairings.cancel()
        pairing = false
      }
      FastSheet(true, close) {
        PairScreen(pairings, environments, { core.host(it)?.model?.value }, close)
      }
    } else {
      HandoffSheet(state, controller::move, controller::refresh, controller::cancel, controller::adopt,
        onDismiss, onOpen, link, { id ->
          if (link == null || link == LinkStatus.NeedsPairing) pairing = true else core.host(id)?.reconnect()
        }, core::scratchHandoffGzip)
    }
  }
}

@Composable
internal fun HandoffSheet(
  state: HandoffState,
  move: (EnvironmentId, ProjectId?) -> Unit,
  refresh: () -> Unit,
  cancel: () -> Unit,
  adopt: () -> Unit,
  onDismiss: () -> Unit,
  onOpen: (ThreadRef) -> Unit,
  link: LinkStatus?,
  connect: (EnvironmentId) -> Unit,
  supportsGzip: suspend (EnvironmentId) -> Boolean = { false },
) {
  var foldersOpen by remember(state) { mutableStateOf(false) }
  FastSheet(true, { if (foldersOpen) foldersOpen = false else onDismiss() }) {
    val colors = Fast.colors
    val type = Fast.type
    Row(
      Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Txt(if (foldersOpen) "Choose a folder" else "Move thread", type.headlineBold, colors.foreground, Modifier.weight(1f).semantics { heading() })
      if (state is HandoffState.Choosing && !foldersOpen) IconButton(Glyphs.Refresh, "Refresh computers", refresh)
      IconButton(Glyphs.Close, if (foldersOpen) "Close folders" else "Close move sheet", {
        if (foldersOpen) foldersOpen = false else onDismiss()
      })
    }
    if (state is HandoffState.Choosing) {
      Picker(state, foldersOpen, { foldersOpen = it }, move, supportsGzip)
    } else {
      Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        val message = when (state) {
          is HandoffState.AwaitingAdoption -> "This thread arrived over a limited link. Take ownership to let its agent use this computer’s normal access."
          HandoffState.Adopting -> "Taking ownership…"
          HandoffState.Loading -> "Checking linked computers…"
          is HandoffState.Starting -> "Moving the conversation and code to ${state.label}…"
          is HandoffState.Pending -> "Waiting for the turn to finish before moving to ${state.label}."
          is HandoffState.Departing -> if (state.confirming) "Confirming the move on ${state.label}…" else "Transferring to ${state.label}…"
          is HandoffState.Moved -> "Moved to ${state.label}. This copy is now read-only."
          is HandoffState.Failed -> state.message
          HandoffState.Cancelling -> "Clearing the move…"
          HandoffState.Cancelled -> "The thread stayed on this computer."
          is HandoffState.Choosing -> return@Column
        }
        Txt(message, type.body, if (state is HandoffState.Failed) colors.dangerForeground else colors.foreground,
          Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        when (state) {
          is HandoffState.AwaitingAdoption -> {
            state.error?.let { Txt(it, type.footnote, colors.dangerForeground) }
            Action("Take ownership", adopt)
          }
          is HandoffState.Failed -> {
            Action("Try again", refresh)
            if (state.id != null) Action("Dismiss failed move", cancel, ButtonTone.Secondary)
          }
          is HandoffState.Pending -> Action("Cancel move", cancel, ButtonTone.Secondary)
          is HandoffState.Moved -> when (link) {
            LinkStatus.Online -> Action("Open thread", { onOpen(state.destination) })
            null, LinkStatus.NeedsPairing -> Action("Pair with ${state.label}", { connect(state.destination.environmentId) })
            LinkStatus.Connecting -> Txt("Connecting to ${state.label}…", type.body, colors.foregroundMuted)
            else -> Action("Reconnect to ${state.label}", { connect(state.destination.environmentId) })
          }
          HandoffState.Cancelled -> Action("Choose another computer", refresh)
          is HandoffState.Departing ->
            Txt("You can close this sheet. The move continues on the host.", type.footnote, colors.foregroundMuted)
          else -> Unit
        }
      }
    }
  }
}

@Composable
private fun Picker(
  state: HandoffState.Choosing,
  foldersOpen: Boolean,
  showFolders: (Boolean) -> Unit,
  move: (EnvironmentId, ProjectId?) -> Unit,
  supportsGzip: suspend (EnvironmentId) -> Boolean,
) {
  val targets = state.targets
  val colors = Fast.colors
  val type = Fast.type
  var target by remember(targets) { mutableStateOf(targets.singleOrNull { it.unavailable == null }) }
  val chosen = target
  var folder by remember(chosen) { mutableStateOf(chosen?.suggested) }
  val selected = remember(chosen, folder) { chosen?.folders?.find { it.id == folder } }
  if (foldersOpen && chosen != null) {
    BackHandler { showFolders(false) }
    LazyColumn(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
      items(chosen.folders, key = { it.id.value }, contentType = { "folder" }) { item ->
        Choice(item.title, item.path, item == selected, project = true) {
          folder = item.id
          showFolders(false)
        }
      }
    }
    return
  }
  Column(
    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    if (targets.isEmpty()) {
      Txt("No computers are linked to this host. Link one in Settings on desktop or web.", type.body, colors.foreground)
      return@Column
    }
    if (state.requestId != null) {
      Txt("Your agent requested a move. If the turn is still running, the move will wait until it finishes.",
        type.body, colors.foreground)
    }
    Txt("Your conversation and code move together, including uncommitted changes. This copy becomes read-only.",
      type.footnote, colors.foregroundMuted)
    GroupedCard(Modifier.selectableGroup(), header = "Destination computer") {
      targets.forEachIndexed { index, host ->
        if (index > 0) GroupedDivider()
        Choice(host.label, host.unavailable, host == chosen, enabled = host.unavailable == null) { target = host }
      }
    }
    if (chosen != null) {
      if (chosen.scratch) {
        key(chosen.environmentId) {
          val gzip by produceState(false) { value = supportsGzip(chosen.environmentId) }
          Txt(if (gzip) "No project · Supports compressed transfers" else "No project", type.footnote, colors.foregroundMuted)
        }
        Action("Move thread", { move(chosen.environmentId, null) })
        return@Column
      }
      chosen.reason?.let { Txt(it, type.footnote, colors.foregroundMuted) }
      GroupedCard(header = if (selected != null && selected.id == chosen.suggested) "Matched folder" else "Destination folder") {
        Row(
          Modifier.fillMaxWidth().heightIn(min = 56.dp).tap { showFolders(true) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          if (selected != null) ProjectChip(selected.title, Modifier.clearAndSetSemantics {}, 28.dp)
          else Icon(Glyphs.Folder, colors.primaryText, 24.dp)
          Column(Modifier.weight(1f)) {
            Txt(selected?.title ?: "Choose a folder", type.bodyMedium, colors.foreground)
            if (selected != null) Txt(selected.path, type.footnote, colors.foregroundMuted)
          }
          Icon(Glyphs.ChevronRight, colors.primaryText, 18.dp)
        }
      }
      if (selected != null) Action("Move thread", { move(chosen.environmentId, selected.id) })
    }
  }
}

@Composable
private fun Choice(
  label: String,
  detail: String?,
  selected: Boolean,
  enabled: Boolean = true,
  project: Boolean = false,
  choose: () -> Unit,
) {
  val colors = Fast.colors
  Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp)
      .selectable(selected, interactionSource = null, indication = FastPress, enabled = enabled, role = Role.RadioButton, onClick = choose)
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (project) ProjectChip(label, Modifier.clearAndSetSemantics {}, 28.dp)
    Column(Modifier.weight(1f)) {
      Txt(label, Fast.type.bodyMedium, if (!enabled) colors.foregroundMuted else if (selected) colors.primaryText else colors.foreground)
      if (detail != null) Txt(detail, Fast.type.footnote, colors.foregroundMuted)
    }
    if (selected) Icon(Glyphs.Check, colors.primaryText, 20.dp)
  }
}

@Composable
private fun Action(label: String, click: () -> Unit, tone: ButtonTone = ButtonTone.Primary) {
  FastButton(label, tone, click, Modifier.fillMaxWidth().heightIn(min = 48.dp))
}
