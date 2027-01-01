package dev.deepu.fast.app.admin

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.McpSignIn
import kotlinx.coroutines.flow.Flow

@Composable
internal fun McpSignInAction(target: McpSignIn, hosts: () -> Flow<AdminHost?>) {
  var visible by remember(target) { mutableStateOf(false) }
  var signedIn by remember(target) { mutableStateOf(false) }
  if (signedIn) {
    Txt("Signed in to " + target.server, Fast.type.footnoteMedium, Fast.colors.primaryText)
    return
  }
  FastButton("Sign in to " + target.server, if (target.requested) ButtonTone.Primary else ButtonTone.Secondary,
    { visible = true })
  if (!visible) return
  val host by remember(target) { hosts() }.collectAsState(null)
  val current = host
  if (current == null) {
    AdminSheet("Sign in to " + target.server, { visible = false }) {
      Txt("Waiting for this computer to confirm the request.", Fast.type.body, Fast.colors.foreground)
      FastButton("Cancel", ButtonTone.Secondary, { visible = false }, Modifier.fillMaxWidth())
    }
    return
  }
  val scope = rememberCoroutineScope()
  val controller = remember(current, target) { McpSignInController(scope, current, target) }
  McpSignInSheet(controller) {
    signedIn = controller.state.value.signedInAt != null
    visible = false
  }
}

@Composable
fun McpSignInSheet(controller: McpSignInController, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val state by controller.state.collectAsState()
  var callback by remember(controller) { mutableStateOf("") }
  val close = {
    callback = ""
    controller.cancel()
    onDismiss()
  }
  DisposableEffect(controller) { onDispose { controller.cancel() } }
  LaunchedEffect(controller, state.signedInAt) {
    if (state.signedInAt != null) onDismiss()
  }
  val enabled = controller.canWrite && !state.busy && state.problem != AdminProblem.Unconfirmed
  AdminSheet("Sign in to " + controller.target.server, close) {
    Txt("Approve access in your browser. Copy the final page’s address and paste it here, even if the page doesn’t load.",
      Fast.type.body, Fast.colors.foreground)
    FastButton("Open sign-in page", ButtonTone.Secondary, {
      controller.start { url ->
        try {
          context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
          true
        } catch (_: ActivityNotFoundException) {
          false
        } catch (_: SecurityException) {
          false
        }
      }
    }, Modifier.fillMaxWidth(), enabled)
    if (state.waiting) {
      AdminInput("Callback URL", callback, secret = true) { if (!state.busy) callback = it }
      FastButton("Finish sign-in", ButtonTone.Primary, {
        controller.complete(callback)
        callback = ""
      }, Modifier.fillMaxWidth(), enabled && callback.isNotBlank())
    }
    val message = when {
      !controller.canWrite || state.problem == AdminProblem.Denied -> "Sign-in isn’t available for this session."
      state.browserFailed -> "Couldn’t open a browser. Try opening the page again."
      state.problem == AdminProblem.Invalid -> "Check the sign-in address. Use HTTPS or a local callback."
      state.problem == AdminProblem.Unconfirmed -> "Sign-in wasn’t confirmed. Check the thread before starting again."
      state.problem != null -> "Couldn’t finish sign-in. Check the connection and try again."
      else -> null
    }
    if (message != null) Txt(message, Fast.type.footnote, Fast.colors.dangerForeground)
    FastButton("Cancel", ButtonTone.Secondary, close, Modifier.fillMaxWidth())
  }
}
