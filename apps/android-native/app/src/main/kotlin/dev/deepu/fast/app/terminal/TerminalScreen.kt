package dev.deepu.fast.app.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.olderThreadConfirmed
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.ui.GroupedCard
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.draw.clip
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.terminal.TerminalKey
import dev.deepu.fast.core.terminal.TerminalLaunch
import dev.deepu.fast.core.terminal.TerminalSession
import dev.deepu.fast.core.terminal.TerminalSize
import dev.deepu.fast.core.terminal.TerminalStatus
import dev.deepu.fast.core.terminal.TerminalSummary
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun FastColors.terminalInk(tint: Color) = if (isDark) tint else lerp(tint, foreground, .4f)

private data class Selection(val key: TerminalKey, val launch: TerminalLaunch?, val attempt: Int = 0)

@Composable
internal fun TerminalDestination(core: T3Core, route: Route.Terminal, pop: () -> Unit) {
  val workspace = route.workspace
  val environment = workspace.environment
  val computers by core.environments.collectAsStateWithLifecycle()
  val computer = computers.find { it.id == environment }
  val views = computer?.let { core.shell(environment) }
  val shell = views?.collectAsStateWithLifecycle()?.value
  val confirmed = olderThreadConfirmed(core, workspace)
  val access = remember(core, route, shell, confirmed, computer?.link) {
    val tools = core.tools(environment)
    try {
      when {
        computer?.link != LinkStatus.Online || shell?.confirmedSession == null || tools.identity !== shell.confirmedSession -> null
        tools.workspace(workspace.thread) != workspace -> null
        tools.canOperateTerminal -> true
        tools.canReadTerminal -> false
        else -> null
      }
    } finally {
      tools.close()
    }
  }
  val reconnecting = computer != null && computer.link != LinkStatus.NeedsPairing &&
    shell != null && shell.freshness != Freshness.Forbidden && shell.freshness != Freshness.Deleted &&
    (shell.confirmedSession == null || computer.link != LinkStatus.Online ||
      (!confirmed && shell.state?.olderSettled != null && shell.state?.threads?.get(workspace.thread.value) == null))
  var previous by remember(core, route, views) { mutableStateOf<Boolean?>(null) }
  SideEffect { if (access != null || !reconnecting) previous = access }
  val mode = access ?: previous.takeIf { reconnecting }
  if (mode == null) {
    Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
      ToolHeader(TerminalWords.Title, TerminalWords.Unavailable, pop)
    }
  } else {
    key(route) {
      val approval = remember(views) { MutableStateFlow<SessionIdentity?>(null) }
      SideEffect { approval.value = shell?.confirmedSession.takeIf { access != null } }
      TerminalScreen(core, ThreadRef(environment, workspace.thread), workspace.root, mode, pop,
        worktreePath = route.worktree, terminalId = route.terminalId, approval = approval, reconnecting = access == null)
    }
  }
}

@Composable
fun TerminalScreen(
  core: T3Core,
  ref: ThreadRef,
  cwd: String,
  canOperate: Boolean,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  worktreePath: String? = null,
  terminalId: String? = null,
  cursor: TerminalCursor = TerminalCursor.Block,
  approval: StateFlow<SessionIdentity?>? = null,
  reconnecting: Boolean = false,
) {
  BackHandler(onBack = onBack)
  val host = remember(core, ref.environmentId, approval) {
    core.terminals(ref.environmentId)?.let { if (approval == null) it else it.confirmed(approval) }
  }
  if (host == null) {
    Column(modifier.fillMaxSize().background(Fast.colors.screen)) {
      ToolHeader(TerminalWords.Title, TerminalWords.Unavailable, onBack)
    }
    return
  }
  key(ref, terminalId) {
    val launch = TerminalLaunch(cwd.takeIf { it.isNotBlank() }, worktreePath?.takeIf { it.isNotBlank() })
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember(host) {
      mutableStateOf(Selection(TerminalKey(ref.threadId, selectedId ?: terminalId ?: "term-1"), launch.takeIf { selectedId == null && terminalId == null }))
    }
    var choices by remember { mutableStateOf(emptyList<TerminalSummary>()) }
    var listFailed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(host, retry) {
      listFailed = false
      host.list().catch { listFailed = true }.collect { list ->
        choices = list.terminals.filter { it.key.threadId == ref.threadId }
      }
    }
    key(host, selected.attempt, canOperate) {
      val target = remember { selected }
      var viewport by remember { mutableStateOf<TerminalSize?>(null) }
      var initialSize by remember { mutableStateOf<TerminalSize?>(null) }
      var viewer by remember { mutableStateOf<TerminalSession?>(null) }
      LaunchedEffect(Unit) {
        val session = if (canOperate) {
          val size = snapshotFlow { viewport }.filterNotNull().first()
          initialSize = size
          host.attach(this, target.key, (target.launch ?: TerminalLaunch()).copy(size = size))
        } else host.observe(this, target.key)
        viewer = session
        try {
          session.state.first { it.summary?.key == target.key }
          if (selected == target) {
            selectedId = target.key.terminalId
            selected = target.copy(launch = null)
          }
          awaitCancellation()
        } finally {
          session.detach()
        }
      }
      fun open(key: TerminalKey, options: TerminalLaunch? = null) {
        selected = Selection(key, options, target.attempt + 1)
      }
      TerminalView(
        viewer, target.key, canOperate && !reconnecting, choices, listFailed, cursor, onBack, modifier,
        reconnecting = reconnecting,
        viewport = viewport,
        onViewport = { viewport = it },
        initialSize = initialSize,
        onNew = if (canOperate && !reconnecting && launch.cwd != null) {
          { open(TerminalKey(ref.threadId, "term-" + UUID.randomUUID()), launch) }
        } else null,
        onSelect = { open(it) },
        onReconnect = { restart ->
          if (listFailed) retry++
          val summary = viewer?.state?.value?.summary
          val next = when {
            summary == null -> selected.launch
            restart -> TerminalLaunch(summary.cwd, summary.worktreePath, restartIfNotRunning = true)
            else -> null
          }
          open(target.key, next)
        },
      )
    }
  }
}

@Composable
private fun TerminalView(
  session: TerminalSession?,
  key: TerminalKey,
  canOperate: Boolean,
  choices: List<TerminalSummary>,
  listFailed: Boolean,
  cursor: TerminalCursor,
  onBack: () -> Unit,
  modifier: Modifier,
  reconnecting: Boolean,
  viewport: TerminalSize?,
  onViewport: (TerminalSize?) -> Unit,
  initialSize: TerminalSize?,
  onNew: (() -> Unit)?,
  onSelect: (TerminalKey) -> Unit,
  onReconnect: (Boolean) -> Unit,
) {
  val frame = session?.state?.collectAsState()
  val summary by remember(frame) { derivedStateOf { frame?.value?.summary } }
  val connected by remember(frame) { derivedStateOf { frame?.value?.connected == true } }
  val error by remember(frame) { derivedStateOf { frame?.value?.error } }
  val status = summary?.status
  val writable = session != null && canOperate && connected && summary?.key == key && status == TerminalStatus.Running
  val restart = canOperate && (status == TerminalStatus.Exited || status == TerminalStatus.Error || status == TerminalStatus.Closed)
  val reconnectLabel = if (restart) TerminalWords.Restart else TerminalWords.Reconnect
  val state = if (reconnecting) TerminalWords.Reconnecting else TerminalWords.status(status, connected, error)
  val scope = rememberCoroutineScope()
  var failure by remember { mutableStateOf<String?>(null) }
  var sheet by remember(reconnecting) { mutableStateOf(false) }
  val focus = remember { FocusRequester() }
  val keyboard = LocalSoftwareKeyboardController.current
  val colors = Fast.colors
  val errorInk = if (colors.isDark) colors.statusRose else colors.dangerForeground

  suspend fun request(clearFailure: Boolean = true, block: suspend () -> Unit) {
    try {
      block()
      if (clearFailure) failure = null
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (exception: Exception) {
      failure = exception.message ?: TerminalWords.Failed
    }
  }

  var requested by remember(session) { mutableStateOf(initialSize) }
  LaunchedEffect(viewport, writable) {
    if (writable && viewport != null && viewport != requested) {
      delay(100)
      request(clearFailure = false) {
        requested = viewport
        session.resize(viewport.cols, viewport.rows)
      }
    }
  }

  Column(modifier.fillMaxSize().background(colors.screen).navigationBarsPadding().imePadding()) {
    ToolHeader(TerminalWords.Title, null, onBack, actionCount = 2, secondary = {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        summary?.label?.takeIf { it.isNotBlank() }?.let {
          Txt(it, Fast.type.caption, colors.foregroundMuted, Modifier.weight(1f, false), maxLines = 1)
        }
        Txt(state, Fast.type.captionMedium, if (error != null) errorInk else colors.foregroundMuted,
          Modifier.semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 1)
      }
    }) {
      ToolButton(Glyphs.Terminal, TerminalWords.Pick, { sheet = true }, !reconnecting)
      if (!reconnecting && !writable && (!connected || canOperate)) ToolButton(Glyphs.Refresh, reconnectLabel, { onReconnect(restart) })
      else if (onNew != null) ToolButton(Glyphs.Plus, TerminalWords.New, onNew)
    }
    val notice = failure ?: error ?: if (!canOperate) TerminalWords.ReadOnly else null
    if (notice != null) {
      Txt(notice, Fast.type.caption, if (failure != null || error != null) errorInk else colors.foregroundMuted,
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp), maxLines = 2)
    }
    TerminalCanvas(
      frame, cursor, onViewport,
      scrollTo = { session?.scrollTo(it) },
      modifier = Modifier.fillMaxWidth().weight(1f).background(Color(0xff0a0a0a)).then(
        if (!writable) Modifier else Modifier.clickable(interactionSource = null, indication = null, onClickLabel = TerminalWords.Input) {
          focus.requestFocus()
          keyboard?.show()
        },
      ),
    )
    if (writable) {
      ToolBand(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) { band ->
        Box(Modifier.fillMaxWidth().then(band).glassSurface(GlassStyle.Control, 28.dp, colors.control, stretch = true).clip(CircleShape)) {
        TerminalKeys(focus, write = { scope.launch { request { session.write(it) } } }, paste = { scope.launch { request { session.paste(it) } } })
        }
      }
    } else if (canOperate && (summary == null || status == TerminalStatus.Starting) && error == null) {
      Spacer(Modifier.height(60.dp))
    }
  }

  WorkspaceToolSheet(sheet, { sheet = false }, terminal = true) {
    ToolHeader(TerminalWords.Title, null, null, inset = false) {
      ToolButton(Glyphs.Close, "Dismiss sessions", { sheet = false })
    }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(15.dp)) {
      item("sessions", "heading") { SessionHeading("Sessions", choices.size) }
      if (listFailed) item("error", "error") { Txt(TerminalWords.ListFailed, Fast.type.footnote, errorInk, Modifier.padding(16.dp)) }
      itemsIndexed(choices, key = { _, item -> "session:${item.key.terminalId}" }, contentType = { _, _ -> "session" }) { index, item ->
        val current = item.key == key
        Box(Modifier.groupRow(index == 0, index == choices.lastIndex && onNew == null)) {
          SessionRow(item.label.ifBlank { TerminalWords.Title }, TerminalWords.status(item.status, true, null), current) {
            sheet = false
            if (!current) onSelect(item.key)
          }
        }
      }
      if (onNew != null) item("new", "action") {
        TerminalAction(TerminalWords.New, Glyphs.Plus, colors.primaryText, Modifier.groupRow(choices.isEmpty(), true)) {
          sheet = false
          onNew()
        }
      }
      item("actions", "actions") {
        SessionHeading(TerminalWords.Actions)
        GroupedCard {
          if (writable) GroupedRow(TerminalWords.Clear, onClick = {
            sheet = false
            scope.launch { request { session.clear() } }
          })
          GroupedRow(reconnectLabel, leading = { Icon(Glyphs.Refresh, colors.icon, 20.dp) }, onClick = {
            sheet = false
            onReconnect(restart)
          })
          if (session != null && canOperate && connected) {
            TerminalAction(TerminalWords.Close, Glyphs.Close, colors.dangerForeground) {
              sheet = false
              scope.launch {
                request {
                  session.close()
                  onBack()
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
internal fun TerminalAction(title: String, glyph: Glyph, tint: Color, modifier: Modifier = Modifier,
  detail: String? = null, click: () -> Unit,
) {
  Row(modifier.fillMaxWidth().heightIn(min = if (detail == null) 56.dp else 68.dp)
    .fastClickable(FastPressFeedback.Row, onClick = click).padding(horizontal = 18.dp, vertical = 10.dp),
    Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
    Icon(glyph, tint, 22.dp)
    Column(Modifier.weight(1f)) {
      Txt(title, Fast.type.bodyMedium, tint)
      if (detail != null) Txt(detail, Fast.type.footnote, Fast.colors.foregroundMuted)
    }
  }
}

@Composable
internal fun SessionHeading(label: String, count: Int? = null) {
  Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp)) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.foregroundMuted, Modifier.weight(1f))
    if (count != null) Txt(count.toString(), Fast.type.labelTnum, Fast.colors.foregroundMuted)
  }
}

@Composable
internal fun SessionRow(name: String, detail: String, current: Boolean, click: () -> Unit) {
  val colors = Fast.colors
  GroupedRow(name, Modifier.padding(4.dp).heightIn(min = 64.dp).clip(Fast.radius.fieldShape)
    .then(if (current) Modifier.background(colors.choice) else Modifier).semantics { selected = current },
    subtitle = detail, leading = { Icon(Glyphs.Terminal, colors.iconMuted, 21.dp) }, onClick = click,
    trailing = { Icon(if (current) Glyphs.Check else Glyphs.ChevronRight, colors.icon, 18.dp) })
}
