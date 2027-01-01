package dev.deepu.fast.app.cloud

import dev.deepu.fast.app.projects.*
import android.util.Patterns
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.SteppedShimmer
import dev.deepu.fast.app.ui.Txt

@Composable
internal fun ConnectSignInSheet(controller: ConnectController) {
  val active = controller.login
  FastSheet(active != null, controller::dismissLogin) {
    var lastForm by remember { mutableStateOf(active) }
    if (active != null) SideEffect { lastForm = active }
    val form = active ?: lastForm ?: return@FastSheet
    val factor = form.factor
    val enabled = controller.login != null && !controller.busy && !controller.limited
    Column(
      Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Txt("Sign in to T3 Connect", Fast.type.titleBold, Fast.colors.foreground)
      if (form.email.isNotEmpty()) {
        Txt(when {
          factor != Factor.Email -> maskedAccount(form.email)
          form.deliveries > 1 -> "New code sent to ${maskedAccount(form.email)}"
          else -> "Code sent to ${maskedAccount(form.email)}"
        },
          Fast.type.footnote, Fast.colors.foregroundMuted)
      }
      if (controller.busy) SteppedShimmer("Please wait…", Fast.type.footnote)
      if (form.email.isEmpty() || factor != null) {
        key(form) { LoginField(factor, controller) }
      } else {
        if (active != null) controller.error?.let { InlineError(it) }
      }
      for (choice in form.choices) {
        if (choice != factor || choice == Factor.Email) {
          val resend = choice == Factor.Email && form.deliveries > 0
          PillButton(
            if (resend) "Resend code" else choice.action,
            if (factor == null) ButtonTone.Primary else ButtonTone.Secondary,
            { controller.select(choice) }, Modifier.fillMaxWidth(), enabled,
          )
        }
      }
      if (form.email.isNotEmpty()) {
        PillButton("Change email", ButtonTone.Secondary, controller::editEmail, Modifier.fillMaxWidth(), active != null && !controller.busy)
      }
      PillButton("Cancel", ButtonTone.Secondary, controller::dismissLogin, Modifier.fillMaxWidth(), active != null)
    }
  }
}

@Composable
private fun LoginField(factor: Factor?, controller: ConnectController) {
  val label = factor?.label ?: "Email address"
  val focus = remember { FocusRequester() }
  var value by remember { mutableStateOf("") }
  var validation by remember { mutableStateOf<String?>(null) }
  val enabled = controller.login != null && !controller.busy && !controller.limited
  val keyboard = when (factor) {
    null -> KeyboardType.Email
    Factor.Password -> KeyboardType.Password
    Factor.Backup -> KeyboardType.Ascii
    Factor.Email, Factor.Totp -> KeyboardType.NumberPassword
  }
  fun submit() {
    if (!enabled) return
    val input = if (factor == Factor.Password) value else value.trim()
    validation = when (factor) {
      null -> if (!Patterns.EMAIL_ADDRESS.matcher(input).matches()) "Enter a valid email address." else null
      Factor.Password -> if (input.isEmpty()) "Enter your password." else null
      Factor.Backup -> if (input.isEmpty()) "Enter a backup code." else null
      Factor.Email, Factor.Totp -> if (input.length != 6 || input.any { it !in '0'..'9' }) "Enter the six-digit code." else null
    }
    if (validation == null) {
      if (factor == null) controller.begin(input) else controller.verify(input)
    }
  }
  val colors = Fast.colors
  val shape = Fast.radius.fieldShape
  Txt(label, Fast.type.footnoteMedium, colors.foreground)
  BasicTextField(
    value, { value = it; validation = null },
    Modifier.fillMaxWidth().heightIn(min = Fast.size.touch).focusRequester(focus)
      .semantics { contentDescription = label }.background(colors.card, shape).border(1.dp, colors.border, shape),
    readOnly = controller.busy,
    singleLine = true,
    textStyle = Fast.theme.composerTextStyle,
    cursorBrush = SolidColor(colors.primary),
    keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done, autoCorrectEnabled = false),
    keyboardActions = KeyboardActions(onDone = { submit() }),
    visualTransformation = if (factor == Factor.Password || factor == Factor.Backup) PasswordVisualTransformation() else VisualTransformation.None,
    decorationBox = { field -> Box(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) { field() } },
  )
  LaunchedEffect(focus) { focus.requestFocus() }
  if (controller.login != null) (validation ?: controller.error)?.let { InlineError(it) }
  PillButton(if (factor == null) "Continue" else "Verify", ButtonTone.Primary, ::submit, Modifier.fillMaxWidth(), enabled)
}

@Composable
internal fun InlineError(message: String) {
  Txt(message, Fast.type.footnote, Fast.colors.dangerForeground, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
