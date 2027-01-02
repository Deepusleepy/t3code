package dev.deepu.fast.app.actions

import dev.deepu.fast.app.ui.LocalConnectingHosts
import dev.deepu.fast.app.settings.settingsCanvas
import dev.deepu.fast.app.settings.SettingsHeader
import dev.deepu.fast.app.settings.GlassAction

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.DividerHeader
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.PENDING_ALPHA
import dev.deepu.fast.app.ui.ProjectBadge
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.displayTitle
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.actions.ArchivedHandle
import dev.deepu.fast.core.actions.ArchivedModel
import dev.deepu.fast.core.actions.ArchivedState
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core

@Composable
fun ArchivedScreen(core: T3Core, onBack: () -> Unit) {
  val theme = Fast.theme
  val environments by core.environments.collectAsStateWithLifecycle()
  val ids = remember(environments) { environments.map { it.id } }
  val handles = remember(ids) { ids.map(core::archived) }
  DisposableEffect(handles) { onDispose { handles.forEach(ArchivedHandle::close) } }
  var menu by remember { mutableStateOf<ThreadListRow?>(null) }
  Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(settingsCanvas)) {
      SettingsHeader("Archived", null, onBack) {
        GlassAction(Glyphs.Refresh, "Refresh", click = { handles.forEach(ArchivedHandle::refresh) })
      }
      Box(Modifier.weight(1f).fillMaxWidth()) {
        val models = handles.map { it.model.collectAsStateWithLifecycle().value }
        if (models.all { it.state == ArchivedState.Ready && it.rows.isEmpty() }) {
          EmptyState("Nothing archived", "Threads you archive show here, ready to restore.", Modifier.align(Alignment.Center))
        } else {
          LazyColumn(Modifier.fillMaxSize()) {
            for ((index, model) in models.withIndex()) {
              val host = environments.getOrNull(index) ?: continue
              item(key = "host:${host.id.value}", contentType = "host") { DividerHeader(hostLine(host, model, environments.size)) }
              items(model.rows.size, key = { "row:${host.id.value}/${model.rows[it].ref.threadId.value}" }, contentType = { "row" }) { at ->
                val row = model.rows[at]
                ArchivedRow(row) { menu = row }
              }
            }
          }
        }
        ActionBar(core, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars).padding(theme.space.gutter))
      }
    }
    menu?.let { row ->
      RowMenu(
        row.displayTitle(),
        row.title,
        choices = null,
        archived = true,
        onPick = { command ->
          core.perform(row.ref, command)
          menu = null
        },
        onClose = { menu = null },
      )
    }
  }
}

@Composable
@NonRestartableComposable
private fun ArchivedRow(row: ThreadListRow, onTap: () -> Unit) {
  val theme = Fast.theme
  val space = theme.space
  Row(
    Modifier
      .fillMaxWidth()
      .tap(onClick = onTap)
      .then(if (row.pending) Modifier.alpha(PENDING_ALPHA) else Modifier)
      .heightIn(min = theme.size.slimRowMinHeight)
      .padding(horizontal = space.rowOuterH + space.rowPadH, vertical = space.unit * 2),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(space.unit * 2),
  ) {
    ProjectBadge(row.projectTitle)
    Txt(row.displayTitle(), theme.type.body, theme.colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    if (row.projectTitle.isNotEmpty()) Txt(row.projectTitle, theme.type.label, theme.colors.foregroundTertiary, maxLines = 1)
  }
}

@Composable
private fun hostLine(host: EnvironmentModel, model: ArchivedModel, hosts: Int): String {
  val name = if (hosts > 1) host.label else "Archived threads"
  return when (model.state) {
    ArchivedState.Loading -> "$name · loading"
    ArchivedState.Ready -> "$name · ${model.rows.size}"
    ArchivedState.Offline -> if (host.id in LocalConnectingHosts.current) "$name · connecting…" else "$name · offline"
    ArchivedState.Failed -> "$name · couldn't load" + (model.message?.let { ": $it" } ?: "")
  }
}
