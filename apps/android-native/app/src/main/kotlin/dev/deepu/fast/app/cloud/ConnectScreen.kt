package dev.deepu.fast.app.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.GroupedDivider
import dev.deepu.fast.app.ui.GroupedRow
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.ConnectPlanner
import dev.deepu.fast.core.cloud.HostRequest
import dev.deepu.fast.core.cloud.OkHttpCloudTransport
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

internal fun connectController(core: T3Core, scope: CoroutineScope, transport: LazyTransport): ConnectController {
  val http by lazy { OkHttpCloudTransport(transport.okHttp) }
  val display = ConnectDisplayHttp { request -> http.execute(request) }
  val engine = core.cloudAccount(display, BuildConfig.VERSION_NAME)
  engine.cellular = { NetworkMonitor.cellular }
  engine.shellHttp = AndroidShellHttp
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
  LaunchedEffect(controller) { controller.restore() }
  LaunchedEffect(firstComputer, connected) {
    if (firstComputer && connected && controller.hasRoutes) onClose()
  }
  BackHandler(onBack = onClose)
  val account = controller.signedInAs
  val enabled = !controller.busy && !controller.signingOut && !controller.limited && !controller.cleanupFailed
  Column(Modifier.fillMaxSize().background(Fast.colors.screen), horizontalAlignment = Alignment.CenterHorizontally) {
    AppBar(ConnectWords.title, null, onClose) {
      if (account != null) IconButton(Glyphs.Refresh, "Refresh", controller::refresh, enabled = enabled)
    }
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
        !controller.restored -> if (!controller.busy) {
          FastButton(ConnectWords.retry, ButtonTone.Secondary, controller::restore, Modifier.fillMaxWidth(), enabled)
        }
        account == null -> {
          Txt("Sign in to find your computers and approve new hosts. Direct pairings work independently.",
            Fast.type.body, Fast.colors.foregroundMuted)
          FastButton("Sign in", ButtonTone.Primary, controller::editEmail, Modifier.fillMaxWidth(), enabled)
        }
        else -> {
          GroupedCard(header = "Account") {
            GroupedRow(account, trailing = {
              FastButton("Sign out", ButtonTone.Danger, controller::signOut, enabled = !controller.signingOut)
            })
          }
          controller.requests?.takeIf { it.isNotEmpty() }?.let { requests ->
            GroupedCard(header = "Pending host approval requests") {
              requests.forEachIndexed { index, request ->
                if (index != 0) GroupedDivider()
                key(request.id) { RequestRow(request, enabled, controller) }
              }
            }
          }
          controller.machines?.let { machines ->
            GroupedCard(header = "Computers") {
              if (machines.isEmpty()) GroupedRow("No linked computers", subtitle = "Link a computer to this account, then refresh.")
              machines.forEachIndexed { index, machine ->
                if (index != 0) GroupedDivider()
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

@Composable
private fun MachineRow(machine: Machine, enabled: Boolean, nowMs: () -> Long, connect: () -> Unit) {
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
  Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Txt(machine.label, Fast.type.bodyMedium, Fast.colors.foreground)
    Txt(status, Fast.type.footnote, when (dial) {
      is CloudDial.Connected -> Fast.colors.statusDone
      is CloudDial.Revoked -> Fast.colors.dangerForeground
      else -> Fast.colors.foregroundMuted
    })
    if (machine.direct) Txt("Also paired directly", Fast.type.label, Fast.colors.foregroundMuted)
    if (dial is CloudDial.Pending) {
      Verification(dial.verificationCode, dial.expiresAtMs, nowMs, "Compare this code on the computer, then approve this device.") { valid ->
        ConnectButton(if (valid) "Check approval" else "Reconnect", machine.label, enabled, connect)
      }
    } else if (machine.link != null && dial !is CloudDial.Connected && dial !is CloudDial.Revoked) {
      val reconnect = machine.availability == Availability.Offline || machine.availability == Availability.Expired
      ConnectButton(if (reconnect) "Reconnect" else "Connect", machine.label, enabled, connect)
    }
  }
}

@Composable
private fun ConnectButton(action: String, label: String, enabled: Boolean, connect: () -> Unit) {
  FastButton(action, ButtonTone.Secondary, connect, Modifier.semantics { contentDescription = "$action · $label" }, enabled)
}

@Composable
private fun RequestRow(request: HostRequest, enabled: Boolean, controller: ConnectController) {
  Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Txt("Reported host name: ${request.hostName}", Fast.type.bodyMedium, Fast.colors.foreground)
    Txt(request.environmentId.value, Fast.type.label, Fast.colors.foregroundMuted)
    Verification(request.verificationCode, request.expiresAtMs, controller.nowMs, "Approve only if the code matches the one on this computer.") { valid ->
      if (valid) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val identity = "${request.hostName} · ${request.verificationCode}"
        FastButton("Approve", ButtonTone.Primary, { controller.decide(request, true) },
          Modifier.weight(1f).semantics { contentDescription = "Approve $identity" }, enabled)
        FastButton("Reject", ButtonTone.Danger, { controller.decide(request, false) },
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
private fun Countdown(remaining: LongState) {
  Txt(ConnectWords.remaining((remaining.longValue + 999) / 1000), Fast.type.label, Fast.colors.foregroundMuted)
}
