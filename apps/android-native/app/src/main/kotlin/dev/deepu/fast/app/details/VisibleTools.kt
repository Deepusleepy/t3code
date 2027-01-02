package dev.deepu.fast.app.details

import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class VisibleTools(val host: String, val row: ThreadSummary?, val tools: HostTools?)

@Composable
internal fun visibleTools(
  core: T3Core,
  ref: ThreadRef,
  confirmed: SessionIdentity? = null,
  keepAcrossPause: Boolean = false,
): VisibleTools {
  val environments by core.environments.collectAsStateWithLifecycle()
  val host = environments.firstOrNull { it.id == ref.environmentId }
  val shell = host?.let { core.shell(it.id) }
  fun summary(view: ShellView) = view.let {
    val row = it.state?.threads?.get(ref.threadId.value)
    Triple(it.confirmedSession, row, row?.let { thread -> view.state?.projects?.get(thread.projectId.value) })
  }
  val current = shell?.let {
    remember(it, ref) { it.map(::summary).distinctUntilChanged() }
      .collectAsStateWithLifecycle(summary(it.value)).value
  }
  val identity = current?.first
  var tools by remember(core, ref, identity, confirmed) { mutableStateOf<HostTools?>(null) }
  if (keepAcrossPause) {
    LifecycleStartEffect(core, ref, identity to confirmed) {
      val opened = if (identity != null && (confirmed == null || confirmed === identity)) core.tools(ref.environmentId) else null
      tools = opened?.takeIf { it.identity === identity }
      onStopOrDispose {
        opened?.close()
        tools = null
      }
    }
  } else {
    LifecycleResumeEffect(core, ref, identity to confirmed) {
      val opened = if (identity != null && (confirmed == null || confirmed === identity)) core.tools(ref.environmentId) else null
      tools = opened?.takeIf { it.identity === identity }
      onPauseOrDispose {
        opened?.close()
        tools = null
      }
    }
  }
  return VisibleTools(host?.label.orEmpty(), current?.second, tools)
}
