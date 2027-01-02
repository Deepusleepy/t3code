package dev.deepu.fast.app.peers

import dev.deepu.fast.app.projects.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.admin.AdminChoices
import dev.deepu.fast.app.admin.AdminInput
import dev.deepu.fast.app.theme.Glyphs
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.admin.AdminProblem
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.peers.*
import kotlinx.coroutines.CoroutineScope

@Composable
internal fun PeerRequestAction(request: PeerRequest?, createStore: (CoroutineScope) -> PeerLinksStore) {
  var visible by remember { mutableStateOf(false) }
  if (request != null) PillButton("Review link request", ButtonTone.Secondary, { visible = true })
  if (visible) {
    val scope = rememberCoroutineScope()
    val store = remember { createStore(scope) }
    PeerLinksSheet(store) { visible = false }
  }
}

@Composable
fun PeerLinksSheet(store: PeerLinksStore, onDismiss: () -> Unit) {
  DisposableEffect(store) {
    val token = store.open()
    onDispose { store.exit(token) }
  }
  val state by store.state.collectAsStateWithLifecycle()
  FastSheet(true, onDismiss) {
    val host = state.host
    PageHeader("Linked computers", onDismiss) {
      ToolbarButton(Glyphs.Refresh, "Refresh", store::refresh, !state.busy && host?.connection != null && host.canReadPeers)
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      if (host != null) Txt(host.label, Fast.type.bodyBold, Fast.colors.foreground)
      val notice = when (state.visibleProblem) {
        AdminProblem.Unconfirmed -> "The change wasn’t confirmed. Refresh and check the thread before trying again."
        AdminProblem.Denied -> "You don’t have permission to manage these links."
        AdminProblem.Offline -> "Reconnect to this computer to see its links."
        AdminProblem.Invalid -> "Couldn’t verify the reply. Refresh to check the links."
        AdminProblem.Failed -> "The request failed. Check the link and try again."
        null -> when {
          state.outcome != null -> state.outcome?.message
          state.busy -> "Working…"
          !state.canWrite -> "View only. Managing links requires access permission."
          host?.canReadPeers == false -> "You can answer requests, but can’t view existing links."
          state.links.isEmpty() && state.requests.isEmpty() -> "No linked computers or pending requests."
          else -> null
        }
      }
      if (notice != null) Txt(notice, Fast.type.footnote,
        if (state.visibleProblem != null || state.terminalFailure != null)
          Fast.colors.dangerForeground else Fast.colors.foregroundMuted)
      key(host) {
        for (request in state.requests) key(request) { PeerRequestsCard(request, state, store) }
        for (peer in state.links) key(peer) { LinkedComputer(peer, state, store) }
      }
      PillButton("Done", ButtonTone.Primary, onDismiss, Modifier.fillMaxWidth())
    }
  }
}

@Composable
fun PeerRequestsCard(request: PeerRequest, state: PeerLinksState, store: PeerLinksStore) {
  var adding by remember(request) { mutableStateOf(false) }
  val target = request.environmentId
  val options = state.links.filter { it.status != PeerStatus.Expired && (target == null || it.id == target) }
  SectionCard {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Txt("Link request", Fast.type.bodyBold, Fast.colors.foreground)
      Txt(request.reason, Fast.type.body, Fast.colors.foreground)
      val suggested = PeerAccess.entries.find { it.wire == request.requestedAccess }
      val detail = listOfNotNull(target?.value ?: request.hint, suggested?.label).joinToString(" · ")
      if (detail.isNotEmpty()) Txt("Requested · $detail", Fast.type.footnote, Fast.colors.foregroundMuted)
      if (state.host?.canWritePeers == true) {
        if (!adding) for (peer in options) {
          Txt(peer.label + " · " + peer.access.label, Fast.type.bodyMedium, Fast.colors.foreground)
          Txt(peer.id.value, Fast.type.footnote, Fast.colors.foregroundMuted)
          PillButton("Approve existing link", ButtonTone.Primary, { store.approve(request, peer) },
            Modifier.fillMaxWidth(), state.canWrite)
        }
        if (adding) {
          var address by remember(request) { mutableStateOf("") }
          var code by remember(request) { mutableStateOf("") }
          val levels = PeerAccess.entries
          var level by remember(request) { mutableStateOf(PeerAccess.Read) }
          Txt("Enter the address and a fresh pairing code from the computer you trust.", Fast.type.footnote, Fast.colors.foregroundMuted)
          AdminInput("Computer URL", address) { address = it }
          AdminChoices(levels.map { it.label }, levels.indexOf(level)) { level = levels[it] }
          AdminInput("Pairing code", code, secret = true) { code = it }
          PillButton("Approve new link", ButtonTone.Primary, {
            store.approve(request, address, level, code)
            code = ""
          }, Modifier.fillMaxWidth(), state.canWrite && validPeerAddress(address) && code.isNotBlank())
          PillButton("Cancel", ButtonTone.Secondary, { adding = false }, Modifier.fillMaxWidth(), !state.busy)
        } else if (target == null || options.isEmpty()) {
          PillButton(if (options.isEmpty()) "Link a computer" else "Link another computer",
            ButtonTone.Secondary, { adding = true }, Modifier.fillMaxWidth(), state.canWrite)
        }
        PillButton("Deny", ButtonTone.Secondary, { store.deny(request) }, Modifier.fillMaxWidth(), state.canWrite)
      }
    }
  }
}

@Composable
private fun LinkedComputer(peer: PeerLink, state: PeerLinksState, store: PeerLinksStore) {
  var editing by remember(peer) { mutableStateOf(false) }
  SectionCard {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Txt(peer.label, Fast.type.bodyBold, Fast.colors.foreground)
      Txt(peer.status.name + " · " + peer.access.label, Fast.type.footnote, Fast.colors.foregroundMuted)
      if (peer.status == PeerStatus.Expired && state.host?.canWritePeers == true) {
        if (peer.urls.isEmpty()) {
          Txt("Re-link from a computer with access to this peer.", Fast.type.footnote, Fast.colors.foregroundMuted)
        } else if (!editing) {
          PillButton("Re-link", ButtonTone.Secondary, { editing = true }, enabled = state.canWrite)
        } else {
          var code by remember { mutableStateOf("") }
          Txt("Confirm the computer and its addresses before entering a fresh code.", Fast.type.footnote, Fast.colors.foregroundMuted)
          Txt(peer.id.value, Fast.type.bodyMedium, Fast.colors.foreground)
          for (url in peer.urls) Txt(url, Fast.type.footnote, Fast.colors.foregroundMuted)
          AdminInput("Fresh pairing code", code, secret = true) { code = it }
          PillButton("Confirm re-link", ButtonTone.Primary, {
            store.relink(peer, code)
            code = ""
            editing = false
          }, Modifier.fillMaxWidth(), state.canWrite && code.isNotBlank())
          PillButton("Cancel", ButtonTone.Secondary, { editing = false }, Modifier.fillMaxWidth())
        }
      }
    }
  }
}
