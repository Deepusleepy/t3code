package dev.deepu.fast.app.pair

import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import dev.deepu.fast.app.ui.TerceBrand
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import dev.deepu.fast.app.BuildConfig
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import java.util.WeakHashMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.projects.*
import dev.deepu.fast.app.settings.Field
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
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
  SettingsPage(if (onConnect == null) "Pair a host" else null, onBack) {
    Box(
      Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = theme.size.readableMaxWidth).fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
      ) {
        if (onConnect != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          TerceBrand()
          Txt("Connect a computer", theme.type.headlineBold, theme.colors.foreground, Modifier.semantics { heading() })
        }
        Form(pairings, environments, routesOf, scans)
        if (pairings.attempt == null && pairings.confirmation == null) {
          val manual = scans && pairings.source == null && !pairings.typing && !pairings.unreachable && pairings.error == null
          if (manual || onConnect != null) SectionCard {
            if (manual) SectionRow("Enter pairing link", leading = {
              Icon(Glyphs.Link, theme.colors.foregroundMuted, 19.dp)
            }, onClick = { pairings.typing = true })
            if (manual && onConnect != null) SectionDivider(43.dp)
            if (onConnect != null) SectionRow("Sign in with T3 Connect", leading = {
              Icon(Glyphs.Person, theme.colors.foregroundMuted, 19.dp)
            }, onClick = onConnect)
          }
        }
        if (pairings.source == null && pairings.attempt == null && pairings.confirmation == null && !pairings.unreachable) {
          ConnectionGuide(scans, pairings.typing || !pairings.isBlank)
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
    SectionCard { SectionRow(target.origin.value) }
    PillButton("Confirm and pair", ButtonTone.Primary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.confirm(target) })
    PillButton("Edit", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = pairings::edit)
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
    null -> Unit
  }
  if (scans && pairings.source == null && !recover) {
    PillButton("Scan QR code", if (writes) ButtonTone.Secondary else ButtonTone.Primary, enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { pairings.scanning = true })
  }
  if (writes) {
    val pastedLink = remember(pairings) { splitsPastedLink(pairings) }
    Labelled("Address") {
      Field(
        pairings.address,
        "http://192.168.1.20:3773",
        label = "Address",
        enabled = !busy,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        transform = pastedLink,
      )
    }
    Labelled("Code") {
      BasicSecureTextField(
        state = pairings.code,
        enabled = !busy,
        textObfuscationMode = TextObfuscationMode.Hidden,
        modifier = Modifier.fillMaxWidth().semantics {
          contentDescription = "Code"
          val mask = AnnotatedString("•".repeat(pairings.code.text.length))
          inputText = mask
          editableText = mask
          FillableData.createFromText(mask.text)?.let { fillableData = it }
          getTextLayoutResult { false }
        }.padding(12.dp),
        textStyle = theme.composerTextStyle,
        cursorBrush = theme.cursorBrush,
        decorator = { inner ->
          Box {
            if (pairings.code.text.isEmpty()) Txt("Pairing code", type.body, colors.placeholder)
            inner()
          }
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Go),
        onKeyboardAction = { pairings.pair() },
      )
    }
  }
  destination?.let { origin ->
    SectionCard { SectionRow("The code goes to ${origin.value}") }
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
  if (recover) PillButton("Edit", ButtonTone.Primary, modifier = Modifier.fillMaxWidth(), onClick = pairings::edit)
  if (!writes && !recover && pairings.source == null) return
  PillButton(
    if (busy) "Pairing…" else "Pair",
    if (recover) ButtonTone.Secondary else ButtonTone.Primary,
    enabled = !busy && pairings.address.text.isNotBlank() && pairings.code.text.isNotBlank(),
    modifier = Modifier.fillMaxWidth(),
    onClick = pairings::pair,
  )
  if (pairings.source != null && !busy) {
    if (scans) PillButton(if (pairings.source == Pairings.Source.Scan) "Scan again" else "Scan QR code", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.scanning = true })
    if (!writes && !recover) PillButton("Edit", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = { pairings.typing = true })
  }
  if (attempt != null) {
    if (attempt.origin != destination) Txt("Still pairing with ${attempt.origin.value}. This one waits until that ends.", type.footnote, colors.foreground)
    PillButton("Cancel", ButtonTone.Secondary, modifier = Modifier.fillMaxWidth(), onClick = pairings::cancel)
    Txt("You can leave this screen. Pairing goes on, and the app tells you how it ended.", type.footnote, colors.foregroundMuted)
  }
}

@Composable
private fun ConnectionGuide(scans: Boolean, editing: Boolean) {
  SectionCard {
    SectionRow("1. Turn on Network access", subtitle = "In T3 Code, open Settings → Sharing & access and turn on Network access.")
    SectionDivider()
    SectionRow("2. Create a pairing link", subtitle = "Choose Authorized clients → Create link for this phone.")
    SectionDivider()
    val action = if (scans && !editing) "Scan the QR code or choose Enter pairing link and paste" else "Paste"
    SectionRow("3. Connect this phone", subtitle = "$action the link into Address. Check the computer’s address, then tap Pair.")
  }
  var expanded by rememberSaveable { mutableStateOf(false) }
  SectionCard(footer = "Keep your pairing link private. Anyone with the link can use it to request access.") {
    SectionRow("Pair from a terminal", leading = {
      Icon(Glyphs.Terminal, Fast.colors.foregroundMuted, 19.dp)
    }, trailing = {
      Icon(if (expanded) Glyphs.ChevronUp else Glyphs.ChevronDown, Fast.colors.iconMuted, 17.dp)
    }, onClick = { expanded = !expanded })
    if (expanded) {
      SectionDivider(43.dp)
      Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Txt("On your computer, run", Fast.type.footnote, Fast.colors.foregroundMuted)
        Command("t3 up --lan")
        Command("t3 pair")
        Txt("For Tailscale, use", Fast.type.footnote, Fast.colors.foregroundMuted)
        Command("t3 pair --tailscale")
      }
    }
  }
}

@Composable
private fun Command(command: String) {
  Txt(command, Fast.type.footnoteMono, Fast.colors.foreground, Modifier.horizontalScroll(rememberScrollState()), maxLines = 1)
}

internal val LocalAllowPreviewCapture = staticCompositionLocalOf { false }

private class SecureWindow(val inherited: Boolean, var owners: Int = 0)
private val secured = WeakHashMap<Window, SecureWindow>()

@Composable
internal fun HiddenFromRecents() {
  if (BuildConfig.DEBUG && LocalAllowPreviewCapture.current) return
  val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: LocalActivity.current?.window ?: return
  DisposableEffect(window) {
    val protection = secured.getOrPut(window) { SecureWindow(window.attributes.flags and FLAG_SECURE != 0) }
    protection.owners++
    window.addFlags(FLAG_SECURE)
    onDispose {
      protection.owners--
      if (protection.owners == 0) window.decorView.post {
        if (protection.owners == 0 && secured.remove(window) === protection && !protection.inherited) {
          window.clearFlags(FLAG_SECURE)
        }
      }
    }
  }
}

@Composable
private fun Labelled(label: String, field: @Composable () -> Unit) {
  SectionCard(header = label) {
    Box(Modifier.padding(8.dp)) { field() }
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
