package dev.deepu.fast.app.access

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.access.AccessAdminStore
import dev.deepu.fast.core.access.MachineAccess
import dev.deepu.fast.core.access.Permission
import dev.deepu.fast.core.access.ServerRegistration
import dev.deepu.fast.core.cloud.OkHttpCloudTransport

private enum class Detail { Permissions, Client, Link, Mint, Guest, Registration }
private data class Selection(val host: EnvironmentId, val detail: Detail, val id: String = "", val registration: ServerRegistration? = null)

@Composable
fun AccessAdminScreen(
  store: AccessAdminStore,
  onCopy: (String) -> Unit,
  onShare: (String) -> Unit,
  onBack: () -> Unit,
) {
  val machines by store.state.collectAsStateWithLifecycle()
  var selection by remember(store) { mutableStateOf<Selection?>(null) }
  DisposableEffect(store) {
    store.open()
    onDispose { store.exit() }
  }
  BackHandler(onBack = onBack)
  Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    AppBar("Sharing & access", null, onBack) {
      IconButton(Glyphs.Refresh, "Refresh", { store.refresh() })
    }
    LazyColumn(
      Modifier.fillMaxSize().navigationBarsPadding(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      if (machines.isEmpty()) item("empty", contentType = "empty") { Note("Connect to a machine to inspect its access.") }
      machines.values.forEach { machine ->
        val id = machine.id
        val grant = machine.grant
        fun select(detail: Detail, target: String = "") { selection = Selection(id, detail, target) }
        item("permissions:${id.value}", contentType = "permissions") {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Txt(machine.name, Fast.type.headlineBold, Fast.colors.foreground)
            machine.error?.let { Note(it, error = true) }
            if (grant == null) {
              if (machine.error == null) Note("Checking permissions…")
            } else {
              GroupedCard(
                header = "Your effective permissions",
                footer = if (grant.canManage) null else "This client can’t manage access on this machine.",
              ) {
                GroupedRow(
                  if (grant.canManage) "Manage access" else "Limited access",
                  subtitle = "${grant.effective.size} permissions granted",
                  leading = { Icon(Glyphs.Shield, Fast.colors.primaryText, 22.dp) },
                  onClick = { select(Detail.Permissions) },
                )
              }
            }
          }
        }
        if (grant == null) return@forEach
        if (grant.canInspect) item("clients:${id.value}", contentType = "clients") {
          GroupedCard(header = "Paired clients") {
            if (machine.clients.isEmpty()) GroupedRow(if (machine.inspecting) "Checking clients…" else "No paired clients")
            machine.clients.forEachIndexed { index, client ->
              key(client.id) {
                if (index != 0) GroupedDivider()
                val status = when {
                  machine.isCurrent(client) -> "This device"
                  client.connected -> "Connected"
                  else -> "Offline"
                }
                GroupedRow(
                  client.name, subtitle = listOfNotNull(status, client.os, client.browser).distinct().joinToString(" · "),
                  leading = { Icon(Glyphs.Person, Fast.colors.foregroundMuted, 22.dp) },
                  onClick = { select(Detail.Client, client.id) },
                )
              }
            }
          }
        }
        if (grant.canInspect || grant.canManage) item("links:${id.value}", contentType = "links") {
          GroupedCard(header = "Pending pairing links") {
            if (grant.canManage) GroupedRow(
              "Create pairing link", subtitle = "Single use",
              leading = { Icon(Glyphs.Plus, Fast.colors.primaryText, 22.dp) },
              onClick = { select(Detail.Mint) },
            )
            if (!grant.canManage && machine.links.isEmpty()) GroupedRow(if (machine.inspecting) "Checking links…" else "No pending links")
            machine.links.forEachIndexed { index, link ->
              key(link.id) {
                if (grant.canManage || index != 0) GroupedDivider()
                GroupedRow(
                  link.label ?: "Link · ${link.id.takeLast(6)}", subtitle = expiry(link.expiresAt),
                  leading = { Icon(Glyphs.Link, Fast.colors.foregroundMuted, 22.dp) },
                  onClick = { select(Detail.Link, link.id) },
                )
              }
            }
          }
        }
        if (Permission.Read in grant.effective) item("shares:${id.value}", contentType = "shares") {
          GroupedCard(header = "Shared conversations") {
            if (machine.shares.isNullOrEmpty()) GroupedRow(when {
              machine.shares != null -> "No shared conversations"
              machine.error != null -> "Shared conversations unavailable"
              else -> "Checking conversations…"
            })
            machine.shares.orEmpty().forEachIndexed { index, share ->
              key(share.shareId) {
                if (index != 0) GroupedDivider()
                GroupedRow(
                  share.title.ifBlank { "Untitled conversation" },
                  subtitle = listOfNotNull(share.guestName ?: "Waiting for guest", share.expiresAt?.let { expiry(it) }).joinToString(" · "),
                  leading = { Icon(Glyphs.Message, Fast.colors.foregroundMuted, 22.dp) },
                  onClick = { select(Detail.Guest, share.threadId.value) },
                )
              }
            }
          }
        }
        if (machine.registered && grant.canManage) item("account:${id.value}", contentType = "account") {
          GroupedCard(header = "T3 Connect") {
            GroupedRow("Deregister server", onClick = { selection = Selection(id, Detail.Registration, registration = machine.registration) })
          }
        }
      }
    }
  }

  val target = selection ?: return
  val machine = machines[target.host] ?: return
  val dismiss = {
    store.dismiss(target.host)
    selection = null
  }
  key(target) {
    when (target.detail) {
      Detail.Mint -> PairingSheet(machine, store, onCopy, onShare, dismiss)
      Detail.Guest -> {
        val share = machine.shares.orEmpty().find { it.threadId.value == target.id }
        if (share == null) AccessSheet("Guest access", machine, dismiss) {
          if (machine.error == null) Note(if (machine.shares == null) "Checking guest access…" else "This link is no longer active.")
        } else GuestShareSheet(store, machine, share.threadId, share.title, onCopy, onShare, dismiss)
      }
      else -> Details(machine, target, store, dismiss)
    }
  }
}

@Composable
private fun Details(machine: MachineAccess, target: Selection, store: AccessAdminStore, dismiss: () -> Unit) {
  val client = machine.clients.find { it.id == target.id }
  val link = machine.links.find { it.id == target.id }
  val grant = machine.grant
  val title = when (target.detail) {
    Detail.Permissions -> "Your effective permissions"
    Detail.Client -> client?.name ?: "Session ended"
    Detail.Link -> link?.label ?: "Pairing link"
    else -> "Deregister server"
  }
  AccessSheet(title, machine, dismiss) {
    if (grant == null) return@AccessSheet
    when (target.detail) {
      Detail.Permissions -> Permissions(grant.effective)
      Detail.Client -> if (client != null) {
        Note(listOfNotNull(client.deviceType, client.os, client.browser, client.ipAddress).joinToString(" · "))
        Note("Signed in ${date(client.issuedAt)} · ${client.method}")
        Note(client.lastConnectedAt?.let { "Last connected ${date(it)}" } ?: "No previous connection")
        Note(expiry(client.expiresAt))
        if (machine.isCurrent(client)) Note("You’re using this session.")
        else if (grant.canManage) {
          ConfirmAction("Revoke access", "End this session on ${machine.name}? Other sessions on this device may also end.", machine.busy) {
            store.revokeClient(machine.id, client.id)
          }
        }
        Permissions(client.permissions)
      } else Note("This client is no longer paired.")
      Detail.Link -> if (link != null) {
        Note("Created ${date(link.createdAt)}")
        Note(expiry(link.expiresAt))
        if (grant.canManage) ConfirmAction("Revoke link", "Anyone with this link will lose the ability to pair.", machine.busy) {
          store.revokeLink(machine.id, link.id)
        }
        Permissions(link.permissions)
      } else Note("This link is no longer pending.")
      Detail.Registration -> if (machine.registration == null) {
        val app = LocalContext.current.applicationContext as? FastApp
        LaunchedEffect(target) { app?.connect?.takeIf { it.signedInAs != null }?.refresh() }
        Note("Server deregistered.")
      } else if (!grant.canManage || machine.registration !== target.registration) {
        Note("Access changed. Check the current link before trying again.")
      } else {
        val app = LocalContext.current.applicationContext as? FastApp
        Note("Remove ${machine.name} from T3 Connect? Remote connections through this account will stop.")
        Action("Confirm deregister server", ButtonTone.Danger, !machine.busy) {
          val transport by lazy { OkHttpCloudTransport(checkNotNull(app).transport.okHttp) }
          store.deregister(checkNotNull(target.registration), { transport.execute(it) }, BuildConfig.VERSION_NAME)
        }
      }
      else -> Unit
    }
  }
}

@Composable
private fun Permissions(scopes: Set<Permission>) {
  if (scopes.isEmpty()) Note("No permissions granted.")
  else GroupedCard(header = "Granted permissions", modifier = Modifier.fillMaxWidth()) {
    scopes.forEachIndexed { index, permission ->
      if (index > 0) GroupedDivider()
      GroupedRow(permission.title, subtitle = permission.wire)
    }
  }
}
