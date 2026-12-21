package dev.deepu.fast.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import kotlinx.coroutines.flow.MutableStateFlow

data class LaunchRequest(
  val seq: Long,
  val thread: ThreadRef? = null,
  val fakeThreadId: String? = null,
  val autoSend: String? = null,
  val pairingUrl: String? = null,
  val shared: String? = null,
  /** True when [shared] was cut to [SHARE_LIMIT] characters. */
  val sharedCut: Boolean = false,
) {
  companion object {
    const val EXTRA_OPEN_THREAD = "open"
    const val EXTRA_AUTO_SEND = "autosend"
    const val SCHEME = "deepufast"
    const val PAIRING_SCHEME = "t3code"

    /** Shared text past this many characters is cut at intake, so one share never outgrows a draft or a message. */
    const val SHARE_LIMIT = 50_000

    fun from(intent: Intent?, seq: Long): LaunchRequest {
      val base =
        if (BuildConfig.LAUNCH_AUTOMATION) {
          LaunchRequest(seq, fakeThreadId = intent?.getStringExtra(EXTRA_OPEN_THREAD), autoSend = intent?.getStringExtra(EXTRA_AUTO_SEND))
        } else LaunchRequest(seq)
      if (intent?.action == Intent.ACTION_SEND) {
        val text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.takeIf { it.isNotBlank() } ?: return base
        if (text.length <= SHARE_LIMIT) return base.copy(shared = text.toString())
        val end = if (Character.isHighSurrogate(text[SHARE_LIMIT - 1])) SHARE_LIMIT - 1 else SHARE_LIMIT
        return base.copy(shared = text.subSequence(0, end).toString(), sharedCut = true)
      }
      val uri = intent?.data ?: return base
      if (uri.scheme == PAIRING_SCHEME) return if (uri.host == "pair") base.copy(pairingUrl = uri.getQueryParameter("pairingUrl")) else base
      if (uri.scheme != SCHEME) return base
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

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setOnExitAnimationListener { splash -> splash.remove() }
    val app = application as FastApp
    launches.value =
      if (savedInstanceState == null) LaunchRequest.from(intent, 1) else LaunchRequest(savedInstanceState.getLong(STATE_LAUNCH_SEQ))
    setContent { FastThemeProvider { FastAppRoot(app.core, app.pairings, app.activities.fronts, launches) } }
  }

  override fun reportFullyDrawn() {
    super.reportFullyDrawn()
    window.decorView.post { (application as FastApp).firstFrame.complete(Unit) }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putLong(STATE_LAUNCH_SEQ, launches.value.seq)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    launches.value = LaunchRequest.from(intent, launches.value.seq + 1)
  }
}

private const val STATE_LAUNCH_SEQ = "launch_seq"
