package dev.deepu.fast.app.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.FastSwitch
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.access.AccessAdminStore
import dev.deepu.fast.core.access.MachineAccess
import dev.deepu.fast.core.access.Permission
import dev.deepu.fast.core.access.toggle
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

@Composable
internal fun date(epochMs: Long): String {
  val format = remember(LocalConfiguration.current) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
  return remember(format, epochMs) { format.format(Date(epochMs)) }
}

@Composable
private fun expired(epochMs: Long): Boolean {
  var ended by remember(epochMs) { mutableStateOf(epochMs <= System.currentTimeMillis()) }
  LaunchedEffect(epochMs) {
    if (!ended) {
      delay(epochMs - System.currentTimeMillis())
      ended = true
    }
  }
  return ended
}

@Composable
internal fun expiry(epochMs: Long, ended: Boolean = expired(epochMs)) = if (ended) "Expired ${date(epochMs)}" else "Expires ${date(epochMs)}"

@Composable
internal fun Note(text: String, error: Boolean = false) {
  Txt(text, Fast.type.footnote, if (error) Fast.colors.dangerForeground else Fast.colors.foregroundMuted)
}

@Composable
internal fun Action(label: String, tone: ButtonTone = ButtonTone.Secondary, enabled: Boolean = true, click: () -> Unit) {
  FastButton(label, tone, click, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled)
}

@Composable
internal fun ConfirmAction(label: String, warning: String, busy: Boolean, onConfirm: () -> Unit) {
  var confirming by remember(label) { mutableStateOf(false) }
  if (confirming) {
    Note(warning)
    Action("Confirm ${label.lowercase()}", ButtonTone.Danger, !busy) {
      confirming = false
      onConfirm()
    }
    Action("Cancel") { confirming = false }
  } else Action(label, ButtonTone.Danger, !busy) { confirming = true }
}

@Composable
internal fun AccessSheet(
  title: String,
  machine: MachineAccess,
  dismiss: () -> Unit,
  content: @Composable ColumnScope.() -> Unit,
) {
  FastSheet(true, dismiss) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Txt(title, Fast.type.titleBold, Fast.colors.foreground)
      Note(machine.name)
      machine.error?.let { Note(it, error = true) }
      if (machine.busy) Note("Waiting for the server…")
      content()
      Action("Done", click = dismiss)
    }
  }
}

private enum class Preset(val label: String) { Full("Full"), ReadOnly("Read-only"), Custom("Custom") }

@Composable
internal fun PairingSheet(
  machine: MachineAccess,
  store: AccessAdminStore,
  onCopy: (String) -> Unit,
  onShare: (String) -> Unit,
  dismiss: () -> Unit,
) {
  val secret = machine.pairing
  var issued by remember { mutableStateOf(false) }
  LaunchedEffect(secret) { if (secret != null) issued = true }
  AccessSheet(if (secret == null && !issued) "Create pairing link" else "Single-use pairing link", machine, dismiss) {
    val grant = machine.grant
    if (grant?.canManage != true) {
      Note("This client can’t create pairing links.")
    } else if (secret != null) {
      val ended = expired(secret.expiresAt)
      Note(expiry(secret.expiresAt, ended))
      if (!ended && !machine.busy) {
        Txt(secret.code, Fast.type.bodyBold, Fast.colors.foreground)
        Note("Save this code now. It won’t be shown again.")
        Action("Copy code", ButtonTone.Primary) { onCopy(secret.code) }
        Action("Share link") { onShare(secret.url) }
      }
      ConfirmAction("Revoke link", "This code and link will stop working.", machine.busy) {
        store.revokeLink(machine.id, secret.id)
      }
    } else if (issued) {
      if (!machine.busy && machine.error == null) Note("This link is no longer pending.")
    } else {
      var preset by remember { mutableStateOf(Preset.ReadOnly) }
      var custom by remember { mutableStateOf(grant.readOnly) }
      val selected = when (preset) {
        Preset.Full -> grant.full
        Preset.ReadOnly -> grant.readOnly
        Preset.Custom -> custom
      }
      Note("One device can use this link. Choose what it can do on this machine.")
      GroupedCard {
        Preset.entries.forEach { option ->
          if (option != Preset.Full) GroupedDivider()
          GroupedRow(
            option.label,
            subtitle = when (option) {
              Preset.Full -> "All available standard permissions"
              Preset.ReadOnly -> "View without making changes"
              Preset.Custom -> "Choose individual permissions"
            },
            value = if (preset == option) "Selected" else null,
            trailing = {},
            onClick = { preset = option },
          )
        }
      }
      if (preset == Preset.Custom) {
        GroupedCard(header = "Grant permissions") {
          grant.delegatable.forEachIndexed { index, scope ->
            if (index > 0) GroupedDivider()
            GroupedRow(scope.title, subtitle = scope.wire, trailing = {
              FastSwitch(scope in custom, { custom = custom.toggle(scope).intersect(grant.delegatable) }, Modifier.semantics { contentDescription = scope.title })
            })
          }
        }
      }
      if (selected.isEmpty()) Note("Select at least one available permission.")
      else Note(selected.joinToString(" · ") { it.title })
      Action("Create link", ButtonTone.Primary, !machine.busy && grant.allows(selected)) { store.mint(machine.id, selected) }
    }
  }
}

@Composable
fun GuestShareSheet(
  store: AccessAdminStore,
  thread: ThreadRef,
  title: String,
  onCopy: (String) -> Unit,
  onShare: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val machines by store.state.collectAsStateWithLifecycle()
  DisposableEffect(store, thread) {
    store.open(thread)
    onDispose {
      store.dismiss(thread.environmentId)
      store.exit()
    }
  }
  val machine = machines[thread.environmentId]
  if (machine == null) {
    FastSheet(true, onDismiss) {
      Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Note("Connect to this machine to share the conversation.")
        Action("Done", click = onDismiss)
      }
    }
  } else key(thread) {
    GuestShareSheet(store, machine, thread.threadId, title, onCopy, onShare, onDismiss)
  }
}

@Composable
internal fun GuestShareSheet(
  store: AccessAdminStore,
  machine: MachineAccess,
  threadId: ThreadId,
  title: String,
  onCopy: (String) -> Unit,
  onShare: (String) -> Unit,
  dismiss: () -> Unit,
) {
  val share = machine.shares.orEmpty().find { it.threadId == threadId }
  val secret = machine.guest?.takeIf { it.share == share }
  val grant = machine.grant
  AccessSheet("Guest access", machine, dismiss) {
    Txt(title.ifBlank { "Untitled conversation" }, Fast.type.bodyBold, Fast.colors.foreground)
    Note("One guest can read this conversation and suggest messages. You decide what to send.")
    when {
      grant == null -> if (machine.error == null) Note("Checking permissions…")
      Permission.Read !in grant.effective -> Note("This client can’t read conversations.")
      machine.shares == null -> if (machine.error == null) Note("Checking guest access…")
      share == null && !grant.canShare -> Note("This client can’t create guest links.")
      share == null && machine.sharingEnabled == null -> if (machine.error == null) Note("Checking guest access…")
      share == null && machine.sharingEnabled == false -> Note("Guest links require Labs and T3 Connect.")
      share == null -> {
        Note("Guest links need T3 Connect and expire after 24 hours.")
        Action("Create guest link", ButtonTone.Primary, !machine.busy) { store.createGuest(machine.id, threadId, title) }
      }
      else -> {
        Note(share.guestName?.let { "Joined by $it" } ?: "Waiting for guest")
        val expiresAt = share.expiresAt
        val ended = expiresAt != null && expired(expiresAt)
        if (expiresAt != null) Note(expiry(expiresAt, ended))
        if (secret != null && share.guestName == null && expiresAt != null && !ended) {
          Note("Copy or share now. This single-use URL won’t be shown again.")
          Action("Copy guest link", ButtonTone.Primary) { onCopy(secret.url) }
          Action("Share guest link") { onShare(secret.url) }
        }
        if (grant.canShare && machine.sharingEnabled == true) ConfirmAction("Replace link", "The current guest link and guest session will stop working.", machine.busy) {
          store.createGuest(machine.id, threadId, title, share.shareId)
        }
        if (grant.canStop) ConfirmAction("Stop sharing", "This ends the current guest link for this conversation.", machine.busy) {
          store.stopGuest(machine.id, share)
        } else Note("This client can’t stop sharing.")
      }
    }
  }
}
