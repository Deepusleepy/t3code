package dev.deepu.fast.app.admin

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.McpSignIn
import kotlinx.coroutines.flow.Flow

@Composable
internal fun McpSignInAction(target: McpSignIn, hosts: () -> Flow<AdminHost?>) {
  var visible by rememberSaveable(target) { mutableStateOf(false) }
  var signedIn by rememberSaveable(target) { mutableStateOf(false) }
  if (signedIn) {
    Txt("Signed in to " + target.server, Fast.type.footnoteMedium, Fast.colors.primaryText)
    return
  }
  FastButton("Sign in to " + target.server, if (target.requested) ButtonTone.Primary else ButtonTone.Secondary,
    { visible = true })
  if (!visible) return
  val host by remember(target) { hosts() }.collectAsState(null)
  val scope = rememberCoroutineScope()
  fun create() = McpSignInController(scope, target) { host }
  val saver = listSaver<McpSignInController, String>(
    save = { controller ->
      controller.pending()?.let { (owner, url) ->
        val state = controller.state.value
        listOf(owner.env.value, owner.gen.toString(), url, (state.busy || state.problem == AdminProblem.Unconfirmed).toString(),
          target.threadId.value, target.providerThreadId.orEmpty(), target.server)
      }.orEmpty()
    },
    restore = { values ->
      create().apply {
        if (values.drop(4) == listOf(target.threadId.value, target.providerThreadId.orEmpty(), target.server)) {
          restore(Owner(EnvironmentId(values[0]), values[1].toLong()), values[2], values[3].toBoolean())
        }
      }
    },
  )
  val controller = rememberSaveable(target, saver = saver) { create() }
  McpSignInSheet(controller, host == null) {
    signedIn = controller.state.value.signedInAt != null
    visible = false
  }
}

@Composable
fun McpSignInSheet(controller: McpSignInController, reconnecting: Boolean, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val state by controller.state.collectAsState()
  var callback by rememberSaveable(controller) { mutableStateOf("") }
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
      reconnecting -> "Waiting for this computer to confirm the request."
      !controller.canWrite || state.problem == AdminProblem.Denied -> "Sign-in isn’t available for this session."
      state.browserFailed -> "Couldn’t open a browser. Try opening the page again."
      state.problem == AdminProblem.Invalid -> "Check the sign-in address. Use HTTPS or a local callback."
      state.problem == AdminProblem.Unconfirmed -> "Sign-in wasn’t confirmed. Check the thread before starting again."
      state.problem != null -> "Couldn’t finish sign-in. Check the connection and try again."
      else -> null
    }
    if (message != null) Txt(message, Fast.type.footnote,
      if (reconnecting) Fast.colors.foregroundMuted else Fast.colors.dangerForeground)
  }
}
