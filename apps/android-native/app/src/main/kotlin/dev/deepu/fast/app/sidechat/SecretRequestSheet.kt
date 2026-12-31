package dev.deepu.fast.app.sidechat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.sidechat.SecretField
import dev.deepu.fast.core.sidechat.SecretRequest
import dev.deepu.fast.core.sidechat.SecretTransport

@Composable
fun SecretRequestSheet(
  environmentId: EnvironmentId,
  request: SecretRequest,
  transport: SecretTransport,
  onDismiss: () -> Unit,
) {
  if (!request.answerable) return
  key(environmentId, request, transport) {
    val entries = remember { request.inputs.map { TextFieldState() } }
    var failures by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var closed by remember { mutableStateOf(false) }
    fun clear() = entries.forEach { it.clearEntry() }
    fun dismiss() {
      if (closed || busy) return
      clear()
      closed = true
      onDismiss()
    }
    fun answer(save: Boolean) {
      if (closed || busy) return
      busy = true
      scope.launch {
        try {
          val values = if (save) entries.map { entry -> entry.text.let { value -> CharArray(value.length) { value[it] } } } else null
          clear()
          if (values != null) request.submit(values, transport) else request.decline(transport)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          failures++
          return@launch
        } finally {
          busy = false
        }
        dismiss()
      }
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
          key(failures, field.name) { SecretInput(field, entries[index], request.fields != null, !busy) }
        }
        if (failures > 0) Txt(
          "Couldn’t send the answer. Try again.", Fast.type.footnote, Fast.colors.dangerForeground,
          Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        SheetActions("Decline", { answer(false) }, "Submit", !busy && request.canSubmit { entries[it].text.isNotBlank() }, !busy) {
          answer(true)
        }
      }
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
internal fun TextFieldState.clearEntry() {
  clearText()
  undoState.clearHistory()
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
private fun SecretInput(field: SecretField, entry: TextFieldState, showLabel: Boolean, enabled: Boolean) {
  val label = if (field.optional) "${field.label} (optional)" else field.label
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    if (showLabel) Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground)
    Row(
      Modifier.fillMaxWidth().background(Fast.colors.secondary, Fast.radius.fieldShape)
        .border(1.dp, Fast.colors.foregroundMuted, Fast.radius.fieldShape),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      val modifier = Modifier.weight(1f).semantics {
        contentDescription = label
        if (field.secret) {
          val mask = AnnotatedString("•".repeat(entry.text.length))
          inputText = mask
          editableText = mask
          FillableData.createFromText(mask.text)?.let { fillableData = it }
          getTextLayoutResult { false }
        }
      }.heightIn(min = 52.dp).padding(14.dp)
      val decorator = TextFieldDecorator { inner ->
        Box {
          if (entry.text.isEmpty()) Txt(field.placeholder ?: "Enter value", Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
          inner()
        }
      }
      if (field.secret) {
        var revealed by remember(entry) { mutableStateOf(false) }
        BasicSecureTextField(
          state = entry,
          enabled = enabled,
          modifier = modifier,
          textStyle = Fast.theme.composerTextStyle,
          cursorBrush = Fast.theme.cursorBrush,
          textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
          decorator = decorator,
        )
        Pressable({ revealed = !revealed }, Modifier.sizeIn(minWidth = 64.dp, minHeight = 52.dp),
          label = if (revealed) "Hide ${field.label}" else "Show ${field.label}") {
          Txt(if (revealed) "Hide" else "Show", Fast.type.footnoteMedium, Fast.colors.primaryText)
        }
      } else {
        BasicTextField(
          state = entry,
          enabled = enabled,
          modifier = modifier,
          textStyle = Fast.theme.composerTextStyle,
          cursorBrush = Fast.theme.cursorBrush,
          lineLimits = TextFieldLineLimits.SingleLine,
          decorator = decorator,
        )
      }
    }
  }
}
