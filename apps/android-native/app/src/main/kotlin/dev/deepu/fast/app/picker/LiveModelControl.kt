package dev.deepu.fast.app.picker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalFocusManager
import dev.deepu.fast.app.design.FastMotion
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.*
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Stable
class LiveModelControl(val core: T3Core, val handle: ThreadHandle, val resolveUnlisted: Boolean = false) {
  private fun ThreadModel.activeStop() = stop?.takeIf { status == ThreadStatus.Current && !it.leftBehind }

  private val stops = handle.model.map { it.activeStop() }.distinctUntilChanged()

  @Composable
  internal fun activeStop() = stops.collectAsStateWithLifecycle(handle.model.value.activeStop()).value

  internal var swipe by mutableIntStateOf(0)
  internal var open by mutableStateOf(false)
  val switching = dev.deepu.fast.core.picker.switching(handle.ref)
  val blocked: Boolean get() = switchingNow(handle.ref)
}

@Composable
fun rememberLiveModelControl(core: T3Core, handle: ThreadHandle, resolveUnlisted: Boolean = false) =
  remember(core, handle, resolveUnlisted) { LiveModelControl(core, handle, resolveUnlisted) }

private val usageOptionIds = setOf("serviceTier", "fastMode", "fast", "ultracode")

private data class Current(val settings: RunSettings, val session: SessionIdentity?, val root: String?)

@Composable
fun LiveModelControl(control: LiveModelControl, blocked: Boolean, running: Boolean = control.activeStop() != null, queued: ModelPick? = null, onQueuePick: ((ModelPick) -> Unit)? = null) {
  val core = control.core
  val handle = control.handle
  val ref = handle.ref
  val theme = Fast.theme
  val current by remember(control) {
    handle.model.distinctUntilChanged { a, b -> a.header === b.header && a.confirmedSession === b.confirmedSession }
      .map { Current(it.settings(), it.confirmedSession, it.header.worktreePath ?: it.header.projectRoot) }.distinctUntilChanged()
  }.collectAsStateWithLifecycle(remember(control) {
    handle.model.value.let { Current(it.settings(), it.confirmedSession, it.header.worktreePath ?: it.header.projectRoot) }
  })
  val settings = if (onQueuePick == null) current.settings else current.settings.copy(model = queued)
  val pick = settings.model
  val facts by remember(core, ref) { core.facts.map { it[ref.environmentId] }.distinctUntilChanged() }
    .collectAsStateWithLifecycle(core.facts.value[ref.environmentId])
  var detailed by remember(current.session, facts?.providers) { mutableStateOf<HostFacts?>(null) }
  val hasModes = remember(pick) { pick?.options.orEmpty().any { it.id in usageOptionIds } }
  if (hasModes && detailed == null && current.session != null && !control.open) {
    LaunchedEffect(control, current.session, facts?.providers) {
      val tools = core.tools(ref.environmentId)
      try {
        if (tools.identity === current.session) {
          detailed = (tools.config() as? ToolResult.Ok)?.value?.facts?.takeIf { it.confirmedSession === current.session }
        }
      } finally {
        tools.close()
      }
    }
  }
  val provider = (detailed ?: facts)?.providers?.provider(pick)
  val row = pick?.let { provider?.modelFor(it.model) }
  val driver = provider?.driver ?: pick?.instanceId.orEmpty()
  val label = provider?.let { row?.shortName(it) } ?: pick?.model ?: PickerWords.MODEL
  val modes = remember(pick, row, driver) { pick.usageModes(row, driver) }
  if (blocked) LaunchedEffect(control) { core.watchSwitch(ref, handle.model) }
  val context = LocalContext.current
  val step = control.swipe
  if (step != 0) LaunchedEffect(control, step) {
    val tools = core.tools(ref.environmentId)
    try {
      val workspace = tools.projectWorkspace(ref.threadId) ?: return@LaunchedEffect
      if (tools.identity !== current.session || current.session == null || onQueuePick != null || blocked) return@LaunchedEffect
      val catalog = (tools.config() as? ToolResult.Ok)?.value?.facts ?: return@LaunchedEffect
      if (catalog.confirmedSession !== current.session) return@LaunchedEffect
      detailed = catalog
      val providers = catalog.providersIn(workspace.second)
      val next = nextFavorite(providers, catalog.favoriteRows(), pick, running, step)
      if (next == null) {
        withContext(Dispatchers.Main.immediate) { Toast.makeText(context, "Star another available model to switch", Toast.LENGTH_SHORT).show() }
        return@LaunchedEffect
      }
      val limits = when (val reply = tools.runtimeLimits(next.instanceId, workspace.first.root)) {
        is ToolResult.Ok -> reply.value
        ToolResult.Unsupported -> emptyList()
        else -> return@LaunchedEffect
      }
      if (tools.projectWorkspace(ref.threadId) != workspace) return@LaunchedEffect
      val issue = if (settings.runtime !in runtimeChoices(providers.provider(next), catalog.maxRuntime, limits)) PickerWords.CHECK
      else PickerWords.issue(core.switchModel(tools, handle, workspace.first.root, settings, settings.copy(model = next)))
      if (issue != null) withContext(Dispatchers.Main.immediate) { Toast.makeText(context, issue, Toast.LENGTH_SHORT).show() }
    } finally {
      tools.close()
      control.swipe = 0
    }
  }
  val focus = LocalFocusManager.current
  Pressable(
    { focus.clearFocus(); control.open = true },
    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape),
    enabled = !blocked && step == 0,
    label = if (blocked) PickerWords.WAITING else modes.label(label),
  ) {
    Row(Modifier.animateContentSize(FastMotion.spec(FastMotion.CONTROL))
      .then(if (control.open) Modifier.background(theme.colors.choice, CircleShape).padding(horizontal = 8.dp) else Modifier)
      .heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
      ModelMark(driver, modes)
      if (control.open) Txt(label, theme.type.footnoteMedium, theme.colors.foreground, Modifier.widthIn(max = 112.dp), maxLines = 1)
    }
  }
  if (control.open) {
    val editingQueue = remember { onQueuePick != null }
    if (editingQueue != (onQueuePick != null)) {
      SideEffect { control.open = false }
      return
    }
    val shell = core.shell(ref.environmentId)
    val project = shell?.let { views ->
      val id by remember(views, ref) { views.map { it.state?.threads?.get(ref.threadId.value)?.projectId }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(views.value.state?.threads?.get(ref.threadId.value)?.projectId)
      id
    }
    val unlisted = project == null && control.resolveUnlisted
    val shellSession = if (unlisted) shell?.let { views ->
      remember(views) { views.map { it.confirmedSession }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(views.value.confirmedSession).value
    } else null
    val fallback = if (shellSession != null && shellSession === current.session) {
      remember(control, shellSession, current.root) {
        val tools = core.tools(ref.environmentId)
        try {
          tools.takeIf { it.identity === current.session }?.projectWorkspace(ref.threadId)
        } finally {
          tools.close()
        }
      }
    } else null
    val root = if (unlisted) fallback?.first?.root else current.root
    val policy = project ?: fallback?.second
    ModelPicker(core, ref.environmentId, policy, root, settings, { control.open = false },
      live = true, running = running && onQueuePick == null, threadSession = current.session, queued = onQueuePick != null,
    ) { tools, base, target, catalog ->
      detailed = catalog
      if (policy == null || tools.projectWorkspace(ref.threadId)?.second != policy) return@ModelPicker SwitchResult(SwitchIssue.Changed)
      if (onQueuePick == null) core.switchModel(tools, handle, root.orEmpty(), base, target)
      else {
        onQueuePick(target.model ?: return@ModelPicker SwitchResult(SwitchIssue.Changed))
        SwitchResult()
      }
    }
  }
}
