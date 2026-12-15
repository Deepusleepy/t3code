package dev.deepu.fast.app.web

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.FastClient

private sealed interface WebTarget {
  data object Resolving : WebTarget

  data class Ready(val pairingUrl: String, val destination: String) : WebTarget

  data object Unavailable : WebTarget
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(client: FastClient, environmentId: EnvironmentId, path: String, title: String, onBack: () -> Unit) {
  val theme = Fast.theme
  var target by remember(environmentId, path) { mutableStateOf<WebTarget>(WebTarget.Resolving) }
  var webView by remember { mutableStateOf<WebView?>(null) }
  var canGoBack by remember { mutableStateOf(false) }
  LaunchedEffect(environmentId, path) {
    val url =
      try {
        client.webUrl(environmentId, path)
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        null
      }
    target = url?.let { WebTarget.Ready(it, it.substringBefore("/pair#") + path) } ?: WebTarget.Unavailable
  }
  BackHandler(enabled = canGoBack) { webView?.goBack() }
  Column(Modifier.fillMaxSize().background(theme.colors.header)) {
    AppBar(title = title, subtitle = null, onBack = onBack)
    Box(
      Modifier
        .weight(1f)
        .fillMaxWidth()
        .background(theme.colors.screen)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
    ) {
      when (val current = target) {
        WebTarget.Resolving -> {}
        WebTarget.Unavailable ->
          EmptyState("Not available", "This environment did not provide a web view link.", Modifier.align(Alignment.Center))
        is WebTarget.Ready ->
          AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
              WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                val home = current.destination.removeSuffix(path) + "/"
                var redeemed = false
                webViewClient =
                  object : WebViewClient() {
                    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                      if (!redeemed && url == home) {
                        redeemed = true
                        view.loadUrl(current.destination)
                        view.clearHistory()
                      }
                      canGoBack = redeemed && view.canGoBack()
                    }
                  }
                loadUrl(current.pairingUrl)
                webView = this
              }
            },
            onRelease = { it.destroy() },
          )
      }
    }
  }
}
