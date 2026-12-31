package dev.deepu.fast.app.sidechat

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.sidechat.SecretField
import dev.deepu.fast.core.sidechat.SecretRequest
import dev.deepu.fast.core.sidechat.SecretStatus
import dev.deepu.fast.core.sidechat.SecretTransport

@Composable
fun SecretRequestSheet(request: SecretRequest, transport: SecretTransport, onDismiss: () -> Unit) {
  if (request.status != SecretStatus.Pending) return
  key(request) {
    val entries = remember { request.inputs.map { TextFieldState() } }
    var failures by remember { mutableIntStateOf(0) }
    var closed by remember { mutableStateOf(false) }
    fun clear() = entries.forEach { it.clearText() }
    fun dismiss() {
      if (closed) return
      clear()
      closed = true
      onDismiss()
    }
    fun answer(save: Boolean) {
      if (closed) return
      try {
        if (save) {
          val values = entries.map { entry -> entry.text.let { value -> CharArray(value.length) { value[it] } } }
          clear()
          request.submit(values, transport)
        } else {
          clear()
          request.decline(transport)
        }
      } catch (_: Exception) {
        failures++
        return
      }
      dismiss()
    }
    DisposableEffect(Unit) { onDispose { clear() } }
    if (!closed) SecureSheet(::dismiss) {
      SheetContent(request.label, request.reason) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Icon(Glyphs.Shield, Fast.colors.primaryText, 20.dp)
          val notice = if (request.file) "Saved in a private file on the host. The agent can read it."
            else "Sent privately to the host. The value stays out of chat."
          Txt(notice, Fast.type.footnote, Fast.colors.foreground)
        }
        for ((index, field) in request.inputs.withIndex()) {
          key(failures, field.name) { SecretInput(field, entries[index], request.fields != null) }
        }
        if (failures > 0) Txt("Couldn’t send the answer. Try again.", Fast.type.footnote, Fast.colors.dangerForeground)
        SheetActions("Decline", { answer(false) }, "Submit", request.canSubmit { entries[it].text.isNotBlank() }) {
          answer(true)
        }
      }
    }
  }
}

@Composable
private fun SecureSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
  val host = LocalActivity.current?.window
  DisposableEffect(host) {
    val inherited = host != null && host.attributes.flags and FLAG_SECURE != 0
    host?.addFlags(FLAG_SECURE)
    onDispose { if (!inherited) host?.clearFlags(FLAG_SECURE) }
  }
  FastSheet(true, onDismiss) {
    val window = (LocalView.current.parent as DialogWindowProvider).window
    SideEffect { window.addFlags(FLAG_SECURE) }
    content()
  }
}

@Composable
private fun SecretInput(field: SecretField, entry: TextFieldState, showLabel: Boolean) {
  var revealed by remember(entry) { mutableStateOf(!field.secret) }
  val focus = remember { FocusRequester() }
  val label = if (field.optional) "${field.label} (optional)" else field.label
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    if (showLabel) Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground)
    Row(
      Modifier.fillMaxWidth().background(Fast.colors.secondary, Fast.radius.fieldShape)
        .border(1.dp, Fast.colors.foregroundMuted, Fast.radius.fieldShape),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      BasicSecureTextField(
        state = entry,
        modifier = Modifier.weight(1f).focusRequester(focus).clearAndSetSemantics {
          contentDescription = label
          password()
          onClick { focus.requestFocus() }
          setText {
            entry.setTextAndPlaceCursorAtEnd(it.text)
            true
          }
        }.heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 14.dp),
        textStyle = Fast.theme.composerTextStyle,
        cursorBrush = Fast.theme.cursorBrush,
        textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        decorator = { inner ->
          Box {
            if (entry.text.isEmpty()) Txt(field.placeholder ?: "Enter value", Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
            inner()
          }
        },
      )
      if (field.secret) {
        Pressable({ revealed = !revealed }, Modifier.sizeIn(minWidth = 64.dp, minHeight = 52.dp),
          label = if (revealed) "Hide ${field.label}" else "Show ${field.label}") {
          Txt(if (revealed) "Hide" else "Show", Fast.type.footnoteMedium, Fast.colors.primaryText)
        }
      }
    }
  }
}
