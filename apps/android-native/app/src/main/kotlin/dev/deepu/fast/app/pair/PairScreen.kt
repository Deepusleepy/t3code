package dev.deepu.fast.app.pair

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import dev.deepu.fast.app.settings.Field
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.droppedByPairingAt

@Composable
fun PairScreen(pairings: Pairings, environments: List<EnvironmentModel>, routesOf: (EnvironmentId) -> HostModel?, onBack: (() -> Unit)?, onConnect: (() -> Unit)? = null) {
  HiddenFromRecents()
  val context = LocalContext.current
  val scans = remember(context) { canScan(context) }
  if (pairings.scanning) {
    BackHandler { pairings.scanning = false }
    ScanPane(
      onText = { text ->
        when (val parsed = PairingLinks.parse(text)) {
          is PairingParse.Ok -> {
            pairings.offer(text, Pairings.Source.Scan)
            null
          }
          is PairingParse.Invalid -> parsed.reason.pairingCopy()
        }
      },
      onType = {
        pairings.scanning = false
        pairings.typing = true
      },
      onClose = { pairings.scanning = false },
    )
    return
  }
  val theme = Fast.theme
  Column(Modifier.fillMaxSize().background(theme.colors.screen)) {
    AppBar(title = if (onConnect == null) "Pair a host" else "Connect a computer", subtitle = null, onBack = onBack)
    Box(
      Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().padding(theme.space.gutter),
        verticalArrangement = Arrangement.spacedBy(theme.space.cardGap * 1.5f),
      ) {
        Form(pairings, environments, routesOf, scans)
        if (onConnect != null && pairings.attempt == null && pairings.confirmation == null) {
          Txt("Already use T3 Connect? Sign in to find your computers without a pairing link.", theme.type.footnote, theme.colors.foregroundMuted)
          FastButton("Sign in with T3 Connect", ButtonTone.Secondary, onConnect, Modifier.fillMaxWidth())
        }
      }
    }
  }
}

@Composable
private fun Form(pairings: Pairings, environments: List<EnvironmentModel>, routesOf: (EnvironmentId) -> HostModel?, scans: Boolean) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val attempt = pairings.attempt
  val busy = attempt != null
  val destination by remember(pairings) { derivedStateOf { Origin.parse(pairings.address.text.toString())?.takeIf { it.scheme == "http" || it.scheme == "https" } } }
  val recover = pairings.unreachable && !pairings.typing
  val writes = !recover && (pairings.typing || (pairings.source == null && (!scans || pairings.error != null)))
  pairings.confirmation?.let { target ->
    BackHandler { pairings.edit() }
    Txt("Pair at the new address?", type.headlineBold, colors.foreground)
    Txt("Only send the code if you recognize this computer.", type.body, colors.foregroundMuted)
    Txt(target.origin.value, type.body, colors.foreground)
    FastButton("Confirm and pair", ButtonTone.Primary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.confirm(target) })
    FastButton("Edit", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = pairings::edit)
    return
  }
  when (pairings.source) {
    Pairings.Source.Link -> {
      Txt("Pair with this computer?", type.headlineBold, colors.foreground)
      Txt("A link asked to pair this phone. Only pair if you made that link and the address below belongs to your computer.", type.footnote, colors.foregroundMuted)
    }
    Pairings.Source.Scan -> {
      Txt("Pair with this computer?", type.headlineBold, colors.foreground)
      Txt("Check that the address below belongs to your computer.", type.footnote, colors.foregroundMuted)
    }
    null -> if (!recover && !busy) ConnectionGuide(scans, writes && (pairings.typing || !pairings.isBlank))
  }
  if (scans && pairings.source == null && !recover) {
    FastButton("Scan QR code", if (writes) ButtonTone.Secondary else ButtonTone.Primary, enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { pairings.scanning = true })
  }
  if (writes) {
    val pastedLink = remember(pairings) { splitsPastedLink(pairings) }
    val addressFocus = remember { FocusRequester() }
    if (!scans && pairings.isBlank && !pairings.typing) {
      FastButton("Type it instead", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = {
        pairings.typing = true
        addressFocus.requestFocus()
      })
    }
    Labelled("Address") {
      Field(
        pairings.address,
        "http://192.168.1.20:3773",
        modifier = Modifier.focusRequester(addressFocus),
        label = "Address",
        enabled = !busy,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        transform = pastedLink,
      )
    }
    Labelled("Code") {
      Field(
        pairings.code,
        "Pairing code",
        label = "Code",
        enabled = !busy,
        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Go),
        onKeyboardAction = pairings::pair,
      )
    }
  }
  destination?.let { origin ->
    Txt("The code goes to ${origin.value}", type.footnote, colors.foreground)
    val saved = remember(origin, environments) { environments.firstOrNull { it.origin == origin.value || routesOf(it.id)?.routes.orEmpty().any { route -> route.origin == origin.value } } }
    if (saved != null) {
      val dropped = routesOf(saved.id)?.droppedByPairingAt(origin).orEmpty().joinToString(" and ") { it.origin }
      Txt("You already have ${saved.label} at this address. Pairing again replaces its sign-in.${if (dropped.isEmpty()) "" else " It also removes $dropped, which is not encrypted."}", type.footnote, colors.foregroundMuted)
    }
  }
  pairings.error?.let { Txt(it, type.footnote, colors.dangerForeground) }
  if (pairings.unreachable) {
    Txt("Check that both devices are on the same Wi-Fi or Tailscale network. Try the computer’s local address with the same port.", type.footnote, colors.foregroundMuted)
  }
  if (recover) FastButton("Edit", ButtonTone.Primary, modifier = Modifier.fillMaxWidth(), onClick = pairings::edit)
  if (!writes && !recover && pairings.source == null) {
    FastButton("Type it instead", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.typing = true })
    return
  }
  FastButton(
    if (busy) "Pairing…" else "Pair",
    if (recover) ButtonTone.Secondary else ButtonTone.Primary,
    enabled = !busy && pairings.address.text.isNotBlank() && pairings.code.text.isNotBlank(),
    modifier = Modifier.fillMaxWidth(),
    onClick = pairings::pair,
  )
  if (pairings.source != null && !busy) {
    if (scans) FastButton(if (pairings.source == Pairings.Source.Scan) "Scan again" else "Scan QR code", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.scanning = true })
    if (!writes && !recover) FastButton("Edit", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.typing = true })
  }
  if (attempt != null) {
    if (attempt.origin != destination) Txt("Still pairing with ${attempt.origin.value}. This one waits until that ends.", type.footnote, colors.foreground)
    FastButton("Cancel", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = pairings::cancel)
    Txt("You can leave this screen. Pairing goes on, and the app tells you how it ended.", type.footnote, colors.foregroundMuted)
  }
}

@Composable
private fun ConnectionGuide(scans: Boolean, editing: Boolean) {
  val theme = Fast.theme
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    Txt("1. Turn on Network access", theme.type.bodyMedium, theme.colors.foreground, Modifier.semantics { heading() })
    Txt("On your computer, open T3 Code → Settings → Sharing & access and turn on Network access.", theme.type.footnote, theme.colors.foregroundMuted)
    Txt("2. Create a pairing link", theme.type.bodyMedium, theme.colors.foreground, Modifier.semantics { heading() })
    Txt("Under Authorized clients → Create link, make a link for this phone.", theme.type.footnote, theme.colors.foregroundMuted)
    Txt("3. Connect this phone", theme.type.bodyMedium, theme.colors.foreground, Modifier.semantics { heading() })
    val action = when {
      editing -> "Paste"
      scans -> "Scan the QR code or tap “Type it instead” and paste"
      else -> "Tap “Type it instead” and paste"
    }
    Txt("$action the link into Address. Check the computer’s address, then tap Pair.", theme.type.footnote, theme.colors.foregroundMuted)
    Txt("Using a terminal? Run t3 up --lan, then t3 pair. For Tailscale, use t3 pair --tailscale.", theme.type.footnote, theme.colors.foregroundMuted)
  }
}

@Composable
private fun HiddenFromRecents() {
  val activity = LocalActivity.current ?: return
  DisposableEffect(activity) {
    activity.showInRecents(false)
    onDispose { activity.showInRecents(true) }
  }
}

private fun Activity.showInRecents(shown: Boolean) {
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(shown)
  else if (shown) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
  else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
}

@Composable
private fun Labelled(label: String, field: @Composable () -> Unit) {
  Column(verticalArrangement = Arrangement.spacedBy(Fast.space.unit)) {
    Txt(label, Fast.type.labelMedium, Fast.colors.foregroundMuted)
    field()
  }
}

@OptIn(ExperimentalFoundationApi::class)
private fun splitsPastedLink(pairings: Pairings) = InputTransformation {
  if (changes.changeCount != 1) return@InputTransformation
  val inserted = changes.getRange(0)
  if (inserted.length <= 1) return@InputTransformation
  val pasted = PairingLinks.parse(asCharSequence().substring(inserted.min, inserted.max))
  if (pasted is PairingParse.Ok) {
    replace(0, length, pasted.target.origin.value)
    pairings.replaceCode(pasted.target)
  }
}
