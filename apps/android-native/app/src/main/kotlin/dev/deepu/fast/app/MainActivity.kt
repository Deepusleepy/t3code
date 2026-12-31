package dev.deepu.fast.app

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.os.BundleCompat
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.newthread.Share
import dev.deepu.fast.app.newthread.ShareWindow
import dev.deepu.fast.app.notify.NotificationMode
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow

data class LaunchRequest(
  val seq: Long,
  val thread: ThreadRef? = null,
  val fakeThreadId: String? = null,
  val autoSend: String? = null,
  val pairingUrl: String? = null,
  /** What another app shared. Its images are readable while this activity's task lives. */
  val share: Share? = null,
  /** True when the text of [share] was cut to [SHARE_LIMIT] characters. */
  val shareCut: Boolean = false,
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
        val text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.takeIf { it.isNotBlank() } ?: ""
        if (text.isEmpty() && images.isEmpty()) return base
        val end = if (text.length > SHARE_LIMIT && Character.isHighSurrogate(text[SHARE_LIMIT - 1])) SHARE_LIMIT - 1 else SHARE_LIMIT
        return base.copy(share = Share(UUID.randomUUID().toString(), text.take(end).toString(), images), shareCut = text.length > SHARE_LIMIT)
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
  private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (!granted) (application as FastApp).preferences.value?.notifications?.setMode(NotificationMode.Off)
  }
  private val launches = MutableStateFlow(LaunchRequest(0))
  private lateinit var shareWindow: ShareWindow

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setOnExitAnimationListener { splash -> splash.remove() }
    val app = application as FastApp
    shareWindow = ShareWindow(savedInstanceState?.getString(STATE_WINDOW) ?: UUID.randomUUID().toString())
    if (savedInstanceState == null) {
      take(LaunchRequest.from(intent, 1))
    } else {
      launches.value = LaunchRequest(savedInstanceState.getLong(STATE_LAUNCH_SEQ))
      BundleCompat.getParcelableArrayList(savedInstanceState, STATE_SHARES, Bundle::class.java)?.forEach { Share.from(it)?.let(app.shares::offer) }
    }
    setContent {
      CompositionLocalProvider(LocalPictures provides app.pictures) {
        FastAppRoot(
          app.core, app.pairings, app.shares, app.activities.fronts, launches, window = shareWindow,
          systemDark = isSystemInDarkTheme(),
          onRequestNotificationPermission = {
            if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
          },
        )
      }
    }
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    theme.applyStyle(R.style.Theme_Fast, true)
    enableEdgeToEdge()
    window.setBackgroundDrawableResource(R.color.window_background)
  }

  private fun take(request: LaunchRequest) {
    val share = request.share
    if (share == null) {
      launches.value = request
      return
    }
    if (request.shareCut) Toast.makeText(this, "Only the first ${"%,d".format(LaunchRequest.SHARE_LIMIT)} characters of the shared text were kept.", Toast.LENGTH_LONG).show()
    (application as FastApp).shares.offer(Share(share.id, share.text, share.images, shareWindow.id, shareWindow.writing))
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
    outState.putString(STATE_WINDOW, shareWindow.id)
    val unstored = (application as FastApp).shares.unstored
    if (unstored.isNotEmpty()) outState.putParcelableArrayList(STATE_SHARES, unstored.mapTo(ArrayList(), Share::toBundle))
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    take(LaunchRequest.from(intent, launches.value.seq + 1))
  }
}

private const val STATE_LAUNCH_SEQ = "launch_seq"
private const val STATE_SHARES = "shares"
private const val STATE_WINDOW = "window"
