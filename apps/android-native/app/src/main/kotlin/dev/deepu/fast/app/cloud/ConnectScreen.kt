package dev.deepu.fast.app.cloud

import dev.deepu.fast.app.ui.TerceBrand
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.LazyTransport
import dev.deepu.fast.app.NetworkMonitor
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.ConnectPlanner
import dev.deepu.fast.core.cloud.HostRequest
import dev.deepu.fast.core.cloud.OkHttpCloudTransport
import dev.deepu.fast.core.cloud.OkHttpShellHttp
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

internal fun connectController(core: T3Core, scope: CoroutineScope, transport: LazyTransport): ConnectController {
  val http by lazy { OkHttpCloudTransport(transport.okHttp) }
  val display = ConnectDisplayHttp { request -> http.execute(request) }
  val engine = core.cloudAccount(display, BuildConfig.VERSION_NAME)
  engine.cellular = { NetworkMonitor.cellular }
  engine.slowLink = { NetworkMonitor.slowLink }
  engine.shellHttp = OkHttpShellHttp { transport.okHttp }
  return ConnectController(
    scope, engine, display,
    savedRoutes = core::connectRoutes,
    disconnectRoutes = { core.applyConnectPlan(ConnectPlanner::signOut) },
    onRouteConnected = { core.attachConnect(engine, it) },
    reconcile = { core.applyConnectPlan { engine.plan(it) } },
  )
}

@Composable
internal fun ConnectDestination(core: T3Core, pop: () -> Unit) {
  val app = LocalContext.current.applicationContext as? FastApp
  val scope = androidx.compose.runtime.rememberCoroutineScope()
  val controller = androidx.compose.runtime.remember(core) {
    if (app != null && app.core === core) app.connect else connectController(core, scope, LazyTransport())
  }
  LaunchedEffect(controller, core) {
    core.environments.collect { controller.routesChanged() }
  }
  ConnectScreen(controller, pop)
}

@Composable
internal fun ConnectScreen(controller: ConnectController, onClose: () -> Unit) {
  val firstComputer = remember(controller) { !controller.hasRoutes }
  val connected = controller.machines?.any { it.dial is CloudDial.Connected } == true
  DisposableEffect(controller) {
    controller.setUiActive(true)
    onDispose { controller.setUiActive(false) }
  }
  LaunchedEffect(controller) { controller.restore() }
  LaunchedEffect(controller, controller.requests) {
    val expiry = controller.requests?.filter { it.status == "approved" }?.minOfOrNull { it.expiresAtMs }
      ?: return@LaunchedEffect
    delay(expiry - controller.nowMs())
    controller.expireApprovals()
  }
  LaunchedEffect(firstComputer, connected) {
    if (firstComputer && connected && controller.hasRoutes) onClose()
  }
  val account = controller.signedInAs
  val enabled = !controller.busy && !controller.signingOut && !controller.limited && !controller.cleanupFailed
  SettingsPage(ConnectWords.title, onClose, actions = {
      if (account != null) ToolbarButton(Glyphs.Refresh, "Refresh", controller::refresh, enabled = enabled)
  }) {
    Column(
      Modifier.widthIn(max = Fast.size.readableMaxWidth).fillMaxWidth().navigationBarsPadding()
        .verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
      if (controller.login == null) {
        controller.error?.let { InlineError(it) }
        if (controller.busy || controller.signingOut) {
          SteppedShimmer(if (controller.signingOut) "Signing out…" else "Loading…", Fast.type.footnote)
        }
      }
      when {
        controller.cleanupFailed && account == null -> PillButton("Retry sign out", ButtonTone.Secondary, controller::signOut, Modifier.fillMaxWidth(), !controller.signingOut)
        !controller.restored -> if (!controller.busy) {
          PillButton(ConnectWords.retry, ButtonTone.Secondary, controller::restore, Modifier.fillMaxWidth(), enabled)
        }
        account == null -> ConnectSignIn(enabled, controller::editEmail)
        else -> {
          ConnectAccount(account, !controller.signingOut, controller::signOut)
          controller.requests?.takeIf { it.isNotEmpty() }?.let { requests ->
            SectionCard(header = "Computers waiting to join") {
              requests.forEachIndexed { index, request ->
                if (index != 0) SectionDivider()
                key(request.id) { RequestRow(request, enabled, controller) }
              }
            }
          }
          controller.machines?.let { machines ->
            SectionCard(header = "Computers") {
              if (machines.isEmpty()) SectionRow("No linked computers", subtitle = "Link a computer to this account, then refresh.")
              machines.forEachIndexed { index, machine ->
                if (index != 0) SectionDivider(43.dp)
                key(machine.id) { MachineRow(machine, enabled, controller.nowMs) { controller.connect(machine.id) } }
              }
            }
          }
        }
      }
    }
  }
  ConnectSignInSheet(controller)
}

internal fun maskedAccount(account: String): String {
  val email = account.trim()
  if (email.count { it == '@' } != 1 || email.any { it.isWhitespace() }) return "T3 account"
  val local = email.substringBefore('@')
  val domain = email.substringAfter('@')
  if (local.isEmpty() || domain.isEmpty()) return "T3 account"
  return local.substring(0, local.offsetByCodePoints(0, 1)) + "***@" + domain
}

@Composable
@NonRestartableComposable
internal fun ConnectSignIn(enabled: Boolean, signIn: () -> Unit) {
  TerceBrand()
  Txt("Sign in to find your computers and approve new hosts. Direct pairings work independently.",
    Fast.type.body, Fast.colors.foregroundMuted)
  PillButton("Sign in", ButtonTone.Primary, signIn, Modifier.fillMaxWidth(), enabled)
}

@Composable
@NonRestartableComposable
internal fun ConnectAccount(account: String, enabled: Boolean, signOut: () -> Unit) {
  SectionCard(header = "Account") {
    AccountEmail(account)
  }
  PillButton("Sign out", ButtonTone.Danger, signOut, Modifier.fillMaxWidth(), enabled)
}

@Composable
@NonRestartableComposable
internal fun AccountEmail(account: String, prefix: String = "") {
  SectionRow(prefix + maskedAccount(account), leading = {
    Icon(Glyphs.Person, Fast.colors.foregroundMuted, 19.dp)
  })
}

@Composable
@NonRestartableComposable
internal fun MachineRow(machine: Machine, enabled: Boolean, nowMs: () -> Long, connect: () -> Unit) {
  val dial = machine.dial
  val status = when {
    machine.link == null -> "Publish-only"
    dial is CloudDial.Revoked -> "Revoked"
    dial is CloudDial.Pending -> "Pending device approval"
    dial is CloudDial.Connected -> "Connected"
    else -> when (machine.availability) {
      Availability.Unknown -> "Status unknown"
      Availability.Online -> "Online"
      Availability.Offline -> "Offline"
      Availability.Unavailable -> "Unavailable"
      Availability.Expired -> "Session expired"
    }
  }
  Column {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      Icon(computerIcon(machine.label), Fast.colors.iconMuted, 19.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Txt(machine.label, Fast.type.bodyMedium, Fast.colors.foreground)
        Txt(status, Fast.type.footnote, when (dial) {
          is CloudDial.Connected -> Fast.colors.statusDone
          is CloudDial.Revoked -> Fast.colors.dangerForeground
          else -> if (machine.availability == Availability.Offline) Fast.colors.warningForeground else Fast.colors.foregroundMuted
        })
        if (machine.availability == Availability.Offline && dial == null) {
          Txt("Check that T3 Code is running on this computer.", Fast.type.caption, Fast.colors.foregroundMuted)
        }
        if (machine.direct) Txt("Also paired directly", Fast.type.label, Fast.colors.foregroundMuted)
      }
      if (machine.link != null && dial !is CloudDial.Pending && dial !is CloudDial.Connected && dial !is CloudDial.Revoked) {
        val reconnect = machine.availability == Availability.Offline || machine.availability == Availability.Expired
        ConnectButton(if (reconnect) "Reconnect" else "Connect", machine.label, enabled, connect)
      }
    }
    if (dial is CloudDial.Pending) Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Verification(dial.verificationCode, dial.expiresAtMs, nowMs, "Compare this code on the computer, then approve this device.") { valid ->
        ConnectButton(if (valid) "Check approval" else "Reconnect", machine.label, enabled, connect)
      }
    }
  }
}

@Composable
@NonRestartableComposable
private fun ConnectButton(action: String, label: String, enabled: Boolean, connect: () -> Unit) {
  PillButton(action, ButtonTone.Secondary, connect, Modifier.widthIn(min = 112.dp).semantics { contentDescription = "$action · $label" }, enabled)
}

@Composable
@NonRestartableComposable
private fun RequestRow(request: HostRequest, enabled: Boolean, controller: ConnectController) {
  Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Txt("Reported host name: ${request.hostName}", Fast.type.bodyMedium, Fast.colors.foreground)
    if (request.status == "approved") {
      Txt("Approved. Waiting for the computer to finish linking.", Fast.type.footnote, Fast.colors.statusDone)
      return@Column
    }
    Verification(request.verificationCode, request.expiresAtMs, controller.nowMs, "Approve only if the code matches the one on this computer.") { valid ->
      if (valid) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val identity = "${request.hostName} · ${request.verificationCode}"
        PillButton("Approve", ButtonTone.Primary, { controller.decide(request, true) },
          Modifier.weight(1f).semantics { contentDescription = "Approve $identity" }, enabled)
        PillButton("Reject", ButtonTone.Danger, { controller.decide(request, false) },
          Modifier.weight(1f).semantics { contentDescription = "Reject $identity" }, enabled)
      }
    }
  }
}

@Composable
private fun Verification(
  code: String,
  expires: Long,
  nowMs: () -> Long,
  detail: String,
  actions: @Composable (Boolean) -> Unit,
) {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val remaining = remember(expires) { mutableLongStateOf(expires - nowMs()) }
  val valid by remember(remaining) { derivedStateOf { remaining.longValue > 0 } }
  LaunchedEffect(lifecycle, expires, nowMs) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      while (true) {
        val left = expires - nowMs()
        remaining.longValue = left
        if (left <= 0) break
        delay(minOf(left, 1000L))
      }
    }
  }
  if (valid) {
    val type = Fast.type
    val style = remember(type) { type.titleBold.copy(fontFamily = type.mono) }
    Txt(detail, type.footnote, Fast.colors.foregroundMuted)
    Txt(code, style, Fast.colors.foreground)
  }
  Countdown(remaining)
  actions(valid)
}

@Composable
@NonRestartableComposable
private fun Countdown(remaining: LongState) {
  Txt(ConnectWords.remaining((remaining.longValue + 999) / 1000), Fast.type.label, Fast.colors.foregroundMuted)
}
