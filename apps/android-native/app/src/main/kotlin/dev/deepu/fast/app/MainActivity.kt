package dev.deepu.fast.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.deepu.fast.app.theme.FastThemeProvider

data class LaunchRequest(val threadId: String?, val autoSend: String?) {
  companion object {
    const val EXTRA_CLIENT = "client"
    const val EXTRA_OPEN_THREAD = "open"
    const val EXTRA_AUTO_SEND = "autosend"

    fun from(intent: Intent?) =
      LaunchRequest(intent?.getStringExtra(EXTRA_OPEN_THREAD), intent?.getStringExtra(EXTRA_AUTO_SEND))
  }
}

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    val client = (application as FastApp).client(ClientKind.parse(intent?.getStringExtra(LaunchRequest.EXTRA_CLIENT)))
    val launch = LaunchRequest.from(intent)
    setContent { FastThemeProvider { FastAppRoot(client, launch) } }
  }
}
