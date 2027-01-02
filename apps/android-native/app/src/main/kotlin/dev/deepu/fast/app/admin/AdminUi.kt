package dev.deepu.fast.app.admin

import dev.deepu.fast.app.settings.DetailSheet

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.app.settings.SettingsHeader
import dev.deepu.fast.app.settings.settingsCanvas
import dev.deepu.fast.app.settings.GlassAction
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.admin.*

@Composable
internal fun adminRows(store: AdminStore, page: AdminPage): List<AdminRow> {
  DisposableEffect(store, page) {
    val token = store.open(page)
    onDispose { store.exit(token) }
  }
  return store.state.collectAsStateWithLifecycle().value
}

@Composable
internal fun AdminList(
  title: String,
  rows: List<AdminRow>,
  store: AdminStore,
  modifier: Modifier,
  onBack: (() -> Unit)?,
  content: LazyListScope.(List<AdminRow>) -> Unit,
) {
  var selected by remember { mutableStateOf<Owner?>(null) }
  val filter = selected?.takeIf { owner -> rows.any { it.host.owner == owner } }
  val visible = rows.filter { filter == null || it.host.owner == filter }
  val connecting = LocalConnectingHosts.current
  AdminCollection(title, onBack, store::refresh, modifier, rows.any { !it.busy && it.setup == null }) {
    if (rows.isEmpty()) item("empty", contentType = "empty") {
      EmptyState("No computers paired", "Pair a computer to manage its settings.", Modifier.fillMaxWidth())
    }
    if (rows.size > 1) item("filters", contentType = "filters") {
      AdminChoices(listOf("All computers") + rows.map { it.host.label },
        rows.indexOfFirst { it.host.owner == filter } + 1) { selected = rows.getOrNull(it - 1)?.host?.owner }
    }
    for (row in visible) {
      val notice = when (row.problem) {
        AdminProblem.Offline -> if (row.host.owner.env in connecting) "Connecting…" else "Offline. Reconnect to manage this computer."
        AdminProblem.Denied -> "Access denied. Check your permissions."
        AdminProblem.Invalid -> "Couldn’t read the computer’s reply. Refresh to try again."
        AdminProblem.Failed -> "Request failed. Refresh to check the current settings."
        AdminProblem.Unconfirmed -> "The change wasn’t confirmed. Refresh before trying again."
        null -> when {
          row.busy -> "Working…"
          !row.host.canManage -> "View only. Provider management permission required."
          row.discoveryFailed -> "Couldn’t list servers from agents."
          else -> null
        }
      }
      if (notice != null) item("notice:" + row.host.owner.env.value, contentType = "notice") {
        Txt(row.host.label + " · " + notice, Fast.type.footnote, Fast.colors.foreground)
      }
    }
    content(visible)
  }
}

@Composable
internal fun AdminCollection(
  title: String,
  onBack: (() -> Unit)?,
  refresh: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  content: LazyListScope.() -> Unit,
) {
  val gutter = Fast.space.gutter
  Column(modifier.fillMaxSize().background(settingsCanvas)) {
    val top = SettingsHeader(title, null, onBack, overlay = true) {
      GlassAction(Glyphs.Refresh, "Refresh", refresh, enabled)
    }
    LazyColumn(
      Modifier.fillMaxSize().imePadding().navigationBarsPadding(),
      contentPadding = PaddingValues(gutter, top + 12.dp, gutter, gutter),
      verticalArrangement = Arrangement.spacedBy(14.dp),
      content = content,
    )
  }
}

@Composable
internal fun AdminChoices(labels: List<String>, selected: Int, choose: (Int) -> Unit) {
  Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    labels.forEachIndexed { index, label ->
      val active = selected == index
      Box(
        Modifier.heightIn(min = 44.dp).clip(Fast.radius.buttonShape)
          .background(if (active) Fast.colors.foreground else Fast.colors.groupedCard)
          .selectable(active, interactionSource = null, indication = FastPressFeedback.Row, role = Role.RadioButton) { choose(index) }.padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
      ) {
        Txt(label, Fast.type.footnoteMedium, if (active) Fast.colors.screen else Fast.colors.foreground)
      }
    }
  }
}

@Composable
internal fun AdminSheet(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  DetailSheet(title, dismiss) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      content()
    }
  }
}

@Composable
@NonRestartableComposable
internal fun ConfirmChange(action: String, name: String, host: String, detail: String, dismiss: () -> Unit, commit: () -> Unit) {
  AdminSheet("$action $name?", dismiss) {
    Txt("On $host. $detail", Fast.type.body, Fast.colors.foreground)
    FastButton(action, ButtonTone.Danger, { commit(); dismiss() }, Modifier.fillMaxWidth())
  }
}
