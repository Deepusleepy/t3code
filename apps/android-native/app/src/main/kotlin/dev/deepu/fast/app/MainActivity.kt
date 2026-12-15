package dev.deepu.fast.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.flow.MutableStateFlow

data class LaunchRequest(
  val seq: Long,
  val thread: ThreadRef? = null,
  val fakeThreadId: String? = null,
  val autoSend: String? = null,
  val pairingUrl: String? = null,
) {
  companion object {
    const val EXTRA_CLIENT = "client"
    const val EXTRA_OPEN_THREAD = "open"
    const val EXTRA_AUTO_SEND = "autosend"
    const val SCHEME = "deepufast"

    fun from(intent: Intent?, seq: Long): LaunchRequest {
      val base =
        if (BuildConfig.LAUNCH_AUTOMATION) {
          LaunchRequest(seq, fakeThreadId = intent?.getStringExtra(EXTRA_OPEN_THREAD), autoSend = intent?.getStringExtra(EXTRA_AUTO_SEND))
        } else LaunchRequest(seq)
      val uri = intent?.data?.takeIf { it.scheme == SCHEME } ?: return base
      val segments = uri.pathSegments
      return when (uri.host) {
        "connections" -> base.copy(pairingUrl = uri.getQueryParameter("pairingUrl"))
        "threads" ->
          if (segments.size >= 2) base.copy(thread = ThreadRef(EnvironmentId(segments[0]), ThreadId(segments[1]))) else base
        else -> base
      }
    }
  }
}

class MainActivity : ComponentActivity() {
  private val launches = MutableStateFlow(LaunchRequest(0))
  private lateinit var client: FastClient

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setOnExitAnimationListener { splash -> splash.remove() }
    val requested = if (BuildConfig.LAUNCH_AUTOMATION) ClientKind.parse(intent?.getStringExtra(LaunchRequest.EXTRA_CLIENT)) else null
    client = (application as FastApp).client(requested)
    launches.value =
      if (savedInstanceState == null) LaunchRequest.from(intent, 1) else LaunchRequest(savedInstanceState.getLong(STATE_LAUNCH_SEQ))
    setContent { FastThemeProvider { FastAppRoot(client, launches, onResetLocalData = ::resetLocalData) } }
  }

  private fun resetLocalData() {
    (application as FastApp).resetLocalData()
    recreate()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putLong(STATE_LAUNCH_SEQ, launches.value.seq)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    launches.value = LaunchRequest.from(intent, launches.value.seq + 1)
  }

  override fun onStart() {
    super.onStart()
    client.onForeground()
  }

  override fun onStop() {
    client.onBackground()
    super.onStop()
  }
}

private const val STATE_LAUNCH_SEQ = "launch_seq"
