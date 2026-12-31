package dev.deepu.fast.app.picker

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.ModelFacts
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

  internal var open by mutableStateOf(false)
  val switching = dev.deepu.fast.core.picker.switching(handle.ref)
  val blocked: Boolean get() = switchingNow(handle.ref)
}

@Composable
fun rememberLiveModelControl(core: T3Core, handle: ThreadHandle, resolveUnlisted: Boolean = false) =
  remember(core, handle, resolveUnlisted) { LiveModelControl(core, handle, resolveUnlisted) }

private data class Current(val settings: RunSettings, val session: SessionIdentity?, val root: String?)

private data class LearnedModel(val instanceId: String, val driver: String, val model: ModelFacts)

@Composable
fun LiveModelControl(control: LiveModelControl, blocked: Boolean, running: Boolean = control.activeStop() != null) {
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
  val pick = current.settings.model
  var learned by remember(control, current.session) { mutableStateOf<LearnedModel?>(null) }
  val provider = learned?.takeIf { it.instanceId == pick?.instanceId }
  val row = provider?.model?.takeIf { it.slug == pick?.model || pick?.model in it.aliases }
  val label = row?.shortLabel ?: row?.label ?: pick?.model ?: PickerWords.MODEL
  val effort = pick?.effortLabel(row)
  if (blocked) LaunchedEffect(control) { core.watchSwitch(ref, handle.model) }
  val access = PickerWords.access(current.settings.runtime)
  val colors = theme.colors
  BoxWithConstraints {
    val wide = maxWidth >= 184.dp
    Row(verticalAlignment = Alignment.CenterVertically) {
      Pressable(
        { control.open = true },
        Modifier.weight(1f).heightIn(min = theme.size.touch).clip(CircleShape),
        enabled = !blocked,
        label = if (blocked) PickerWords.WAITING else "${PickerWords.MODEL}, $label",
      ) {
        Row(
          Modifier.background(colors.card, CircleShape).padding(horizontal = 7.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          ProviderMark(provider?.driver ?: pick?.instanceId.orEmpty(), size = 16.dp)
          Txt(if (blocked) PickerWords.SAVING else label, theme.type.labelMedium, colors.foreground, Modifier.weight(1f, fill = false), maxLines = 1)
          if (wide) Icon(Glyphs.ChevronDown, colors.iconMuted, 12.dp)
        }
      }
      Pressable(
        { control.open = true },
        Modifier.width(if (wide) 88.dp else theme.size.touch).heightIn(min = theme.size.touch).clip(CircleShape),
        enabled = !blocked, label = listOfNotNull(effort, access).joinToString(", "),
      ) {
        Box(Modifier.background(colors.subtle, CircleShape).padding(horizontal = 6.dp, vertical = 6.dp)) {
          if (effort != null || wide) Txt(effort ?: access, theme.type.labelMedium, colors.foregroundMuted, maxLines = 1)
          else Icon(Glyphs.Shield, colors.icon, 16.dp)
        }
      }
    }
  }
  if (control.open) {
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
    ModelPicker(core, ref.environmentId, policy, root, current.settings, { control.open = false }, live = true, running = running, threadSession = current.session) { tools, base, target, catalog ->
      if (policy == null || tools.projectWorkspace(ref.threadId)?.second != policy) return@ModelPicker SwitchResult(SwitchIssue.Changed)
      val result = core.switchModel(tools, handle, root.orEmpty(), base, target)
      if (result.issue == null || result.modelApplied) {
        val chosen = target.model
        val source = catalog.providers.provider(chosen)
        learned = if (chosen == null || source == null) null else source.modelFor(chosen.model)?.let {
          LearnedModel(source.instanceId, source.driver, it)
        }
      }
      result
    }
  }
}
