package dev.deepu.fast.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import dev.deepu.fast.app.images.LocalPictures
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
  /** Images another app shared, readable while this activity holds the share. */
  val sharedImages: List<Uri> = emptyList(),
) {
  override fun toString() = "LaunchRequest($seq)"

  companion object {
    const val EXTRA_OPEN_THREAD = "open"
    const val EXTRA_AUTO_SEND = "autosend"
    const val SCHEME = "deepufast"
    const val OFFICIAL_SCHEME = "t3code"

    /** Shared text past this many characters is cut at intake, so one share never outgrows a draft or a message. */
    const val SHARE_LIMIT = 50_000

    fun from(intent: Intent?, seq: Long): LaunchRequest {
      val base =
        if (BuildConfig.LAUNCH_AUTOMATION) {
          LaunchRequest(seq, fakeThreadId = intent?.getStringExtra(EXTRA_OPEN_THREAD), autoSend = intent?.getStringExtra(EXTRA_AUTO_SEND))
        } else LaunchRequest(seq)
      if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return base
      if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
        val images = imagesOf(intent)
        val withImages = if (images.isEmpty()) base else base.copy(sharedImages = images)
        val text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.takeIf { it.isNotBlank() } ?: return withImages
        if (text.length <= SHARE_LIMIT) return withImages.copy(shared = text.toString())
        val end = if (Character.isHighSurrogate(text[SHARE_LIMIT - 1])) SHARE_LIMIT - 1 else SHARE_LIMIT
        return withImages.copy(shared = text.subSequence(0, end).toString(), sharedCut = true)
      }
      val uri = intent?.data ?: return base
      if (uri.scheme != SCHEME && uri.scheme != OFFICIAL_SCHEME) return base
      val segments = uri.pathSegments
      val pairingHost = if (uri.scheme == OFFICIAL_SCHEME) "pair" else "connections"
      return when (uri.host) {
        pairingHost -> base.copy(pairingUrl = uri.getQueryParameter("pairingUrl"))
        "threads" ->
          if (segments.size >= 2) base.copy(thread = ThreadRef(EnvironmentId(segments[0]), ThreadId(segments[1]))) else base
        else -> base
      }
    }
  }
}

private fun imagesOf(intent: Intent): List<Uri> {
  if (intent.type?.startsWith("image/") != true) return emptyList()
  val uris =
    if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
      else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
    } else {
      listOfNotNull(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
      )
    }
  return uris.orEmpty().filterNotNull()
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
    setContent { FastThemeProvider { CompositionLocalProvider(LocalPictures provides app.pictures) { FastAppRoot(app.core, app.pairings, app.activities.fronts, launches) } } }
  }

  override fun reportFullyDrawn() {
    super.reportFullyDrawn()
    window.decorView.post { (application as FastApp).firstFrame.complete(Unit) }
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    (application as FastApp).core.touched()
    return super.dispatchTouchEvent(event)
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
