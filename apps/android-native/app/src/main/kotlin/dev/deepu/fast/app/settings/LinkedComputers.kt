package dev.deepu.fast.app.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.admin.AdminInput
import dev.deepu.fast.app.peers.PeerRequestsCard
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.admin.AdminProblem
import dev.deepu.fast.core.peers.*

@Composable
internal fun LinkedComputers(store: PeerLinksStore, back: () -> Unit) {
  BackHandler(onBack = back)
  DisposableEffect(store) {
    val token = store.open()
    onDispose { store.exit(token) }
  }
  val state by store.state.collectAsStateWithLifecycle()
  val host = state.host
  val notice = when (state.visibleProblem) {
    AdminProblem.Unconfirmed -> "Refresh to confirm the change before trying again."
    AdminProblem.Denied -> "You don’t have permission to manage these links."
    AdminProblem.Offline -> "Reconnect to see linked computers."
    AdminProblem.Invalid, AdminProblem.Failed -> "Couldn’t verify the links. Refresh to try again."
    null -> when {
      state.busy -> "Working…"
      state.outcome != null -> state.outcome?.message
      host?.canReadPeers == false -> "Existing links aren’t visible with your permissions."
      state.links.isEmpty() && state.requests.isEmpty() -> "No linked computers or pending requests."
      !state.canWrite -> "View only"
      else -> null
    }
  }
  SettingsPage("Linked computers", host?.label, back, action = {
    GlassAction(Glyphs.Refresh, "Refresh", store::refresh, !state.busy && host?.connection != null && host.canReadPeers)
  }) {
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    if (notice != null) item {
      Txt(notice, Fast.type.footnote, if (state.visibleProblem != null || state.terminalFailure != null)
        Fast.colors.dangerForeground else Fast.colors.foregroundMuted, inset)
    }
    state.requests.forEach { request ->
      item { androidx.compose.foundation.layout.Box(inset) { PeerRequestsCard(request, state, store) } }
    }
    state.links.forEach { peer ->
      item("link:" + peer.id.value) {
        var editing by remember(peer) { mutableStateOf(false) }
        val expired = peer.status == PeerStatus.Expired && host?.canWritePeers == true
        SettingsCard(inset, null) {
          SettingRow(peer.label, subtitle = peer.status.name + " · " + peer.access.label)
          if (expired) {
            SettingDivider()
            if (peer.urls.isEmpty()) SettingRow("Re-link from a computer with access to this peer.")
            else SettingRow("Re-link", onClick = { editing = true })
          }
        }
        if (expired && editing) {
          var code by remember { mutableStateOf("") }
          DetailSheet("Re-link computer", { editing = false }) {
            Block(Modifier.verticalScroll(rememberScrollState())) {
              Txt("Check these addresses before entering a fresh code.", Fast.type.footnote, Fast.colors.foregroundMuted)
              for (url in peer.urls) Txt(url, Fast.type.footnote, Fast.colors.foreground)
              AdminInput("Fresh pairing code", code, secret = true) { code = it }
              FastButton("Confirm re-link", ButtonTone.Primary, {
                store.relink(peer, code)
                editing = false
              }, Modifier.fillMaxWidth(), state.canWrite && code.isNotBlank())
            }
          }
        }
      }
    }
  }
}
