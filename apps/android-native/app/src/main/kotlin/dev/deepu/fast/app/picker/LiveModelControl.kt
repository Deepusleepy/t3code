package dev.deepu.fast.app.picker

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.ModelFacts
import dev.deepu.fast.core.picker.*
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Stable
class LiveModelControl(val core: T3Core, val handle: ThreadHandle, val resolveUnlisted: Boolean = false) {
  val switching = dev.deepu.fast.core.picker.switching(handle.ref)
  val blocked: Boolean get() = switchingNow(handle.ref)
}

@Composable
fun rememberLiveModelControl(core: T3Core, handle: ThreadHandle, resolveUnlisted: Boolean = false) =
  remember(core, handle, resolveUnlisted) { LiveModelControl(core, handle, resolveUnlisted) }

private data class Current(val settings: RunSettings, val session: SessionIdentity?, val root: String?)

@Composable
fun LiveModelControl(control: LiveModelControl, blocked: Boolean) {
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
  var open by remember(control) { mutableStateOf(false) }
  var learned by remember(control, current.session) { mutableStateOf<Pair<String, ModelFacts>?>(null) }
  val row = learned?.takeIf { it.first == pick?.instanceId }?.second?.takeIf { it.slug == pick?.model || pick?.model in it.aliases }
  val label = row?.shortLabel ?: row?.label ?: pick?.model ?: PickerWords.MODEL
  val effort = pick?.effortLabel(row)
  if (blocked) LaunchedEffect(control) { core.watchSwitch(ref, handle.model) }
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Pressable({ open = true }, Modifier.heightIn(min = theme.size.touch).weight(1f, fill = false), enabled = !blocked) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.iconTextGap)) {
        Txt(label, theme.type.footnoteMedium, theme.colors.foreground, Modifier.weight(1f, fill = false).alignByBaseline(), maxLines = 1)
        if (effort != null) Txt(effort, theme.type.footnote, theme.colors.foregroundMuted, Modifier.alignByBaseline(), maxLines = 1)
        Icon(Glyphs.ChevronDown, theme.colors.foregroundMuted, theme.size.iconSmall)
      }
    }
    if (!blocked) Txt(PickerWords.access(current.settings.runtime), theme.type.footnote, theme.colors.foregroundMuted, maxLines = 1)
    if (blocked) Txt(PickerWords.WAITING, theme.type.label, theme.colors.foregroundMuted, Modifier.weight(1f), maxLines = 2)
  }
  if (open) {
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
    ModelPicker(core, ref.environmentId, policy, root, current.settings, { open = false }, live = true, threadSession = current.session) { tools, base, target, catalog ->
      if (policy == null || tools.projectWorkspace(ref.threadId)?.second != policy) return@ModelPicker SwitchResult(SwitchIssue.Changed)
      val result = core.switchModel(tools, handle, root.orEmpty(), base, target)
      if (result.issue == null || result.modelApplied) learned = target.model?.let { pick -> catalog.providers.provider(pick)?.modelFor(pick.model)?.let { pick.instanceId to it } }
      result
    }
  }
}
