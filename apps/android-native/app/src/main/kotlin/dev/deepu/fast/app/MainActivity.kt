package dev.deepu.fast.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import androidx.core.view.WindowCompat
import dev.deepu.fast.app.nav.DeepLink
import dev.deepu.fast.app.nav.DeepLinkParser
import dev.deepu.fast.app.images.LocalConserveData
import dev.deepu.fast.app.images.LocalPicturesFactory
import dev.deepu.fast.app.newthread.Share
import dev.deepu.fast.app.newthread.ShareWindow
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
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
  val newChat: Boolean = false,
  val link: DeepLink? = null,
  val linkUri: Uri? = null,
) {
  override fun toString() = "LaunchRequest($seq)"

  companion object {
    const val EXTRA_OPEN_THREAD = "open"
    const val EXTRA_AUTO_SEND = "autosend"
    const val SCHEME = "deepufast"
    const val OFFICIAL_SCHEME = "t3code"

    /** Shared text past this many characters is cut at intake, so one share never outgrows a draft or a message. */
    const val SHARE_LIMIT = 50_000

    fun from(intent: Intent?, seq: Long): LaunchRequest = try {
      parse(intent, seq)
    } catch (_: Exception) {
      LaunchRequest(seq)
    }

    private fun parse(intent: Intent?, seq: Long): LaunchRequest {
      val base =
        if (BuildConfig.LAUNCH_AUTOMATION) {
          LaunchRequest(seq, fakeThreadId = intent?.getStringExtra(EXTRA_OPEN_THREAD), autoSend = intent?.getStringExtra(EXTRA_AUTO_SEND))
        } else LaunchRequest(seq)
      if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return base
      if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
        val images = streamsOf(intent)
        val text = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.takeIf { it.isNotBlank() } ?: ""
        if (text.isEmpty() && images.isEmpty()) return base
        val end = if (text.length > SHARE_LIMIT && Character.isHighSurrogate(text[SHARE_LIMIT - 1])) SHARE_LIMIT - 1 else SHARE_LIMIT
        return base.copy(share = Share(UUID.randomUUID().toString(), text.take(end).toString(), images), shareCut = text.length > SHARE_LIMIT)
      }
      val uri = intent?.data ?: return base
      return when (val link = DeepLinkParser.parse(uri.toString())) {
        is DeepLink.Pairing -> base.copy(pairingUrl = link.pairingUrl)
        is DeepLink.NewChat -> LaunchRequest(seq, newChat = true, link = link, linkUri = uri)
        is DeepLink.Thread -> base.copy(thread = link.ref, autoSend = null, link = link, linkUri = uri)
        is DeepLink.Terminal -> LaunchRequest(seq, thread = link.ref, link = link, linkUri = uri)
        is DeepLink.Files -> LaunchRequest(seq, thread = link.ref, link = link, linkUri = uri)
        null -> {
          if (uri.scheme != SCHEME && uri.scheme != OFFICIAL_SCHEME || !uri.isHierarchical) return base
          val parts = uri.pathSegments
          when {
            uri.encodedAuthority == "threads" && parts.size == 2 && uri.query == null && uri.fragment == null &&
              parts.any { '\u001f' in it } && parts.all { DeepLinkParser.validId(it.replace('\u001f', '_')) } ->
              base.copy(thread = ThreadRef(EnvironmentId(parts[0]), ThreadId(parts[1])), autoSend = null)
            else -> base
          }
        }
        else -> LaunchRequest(seq, link = link, linkUri = uri)
      }
    }
  }
}

private fun streamsOf(intent: Intent): List<Uri> {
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
  val streams = uris.orEmpty().filterNotNull()
  val clip = intent.clipData
  val shared = if (streams.isNotEmpty() || clip == null) streams else List(clip.itemCount) { clip.getItemAt(it).uri }.filterNotNull()
  return shared.filter { it.scheme == "content" && !it.authority.isNullOrBlank() && it.authority != "${BuildConfig.APPLICATION_ID}.shared" }.distinct()
}

@Composable
internal fun FastApp.ProvidePictures(content: @Composable () -> Unit) {
  val conserveData = core.conserveData.collectAsStateWithLifecycle().value
  CompositionLocalProvider(LocalPicturesFactory provides ::pictures, LocalConserveData provides conserveData, content = content)
}

internal fun ComponentActivity.systemBars(dark: Boolean) {
  val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
  enableEdgeToEdge(bars, bars)
  val controller = WindowCompat.getInsetsController(window, window.decorView)
  controller.isAppearanceLightStatusBars = !dark
  controller.isAppearanceLightNavigationBars = !dark
}

class MainActivity : ComponentActivity() {
  private val launches = MutableStateFlow(LaunchRequest(0))
  private lateinit var shareWindow: ShareWindow

  override fun onCreate(savedInstanceState: Bundle?) {
    updateBars()
    super.onCreate(savedInstanceState)
    var contentReady = false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val content = findViewById<View>(android.R.id.content)
      content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          if (!contentReady) return false
          content.viewTreeObserver.removeOnPreDrawListener(this)
          return true
        }
      })
      splashScreen.setOnExitAnimationListener { splash ->
        splash.animate().alpha(0f).setDuration(120L).withEndAction { splash.remove() }.start()
      }
    }
    val app = application as FastApp
    shareWindow = ShareWindow(savedInstanceState?.getString(STATE_WINDOW) ?: UUID.randomUUID().toString())
    if (savedInstanceState == null) {
      take(LaunchRequest.from(intent, 1))
    } else {
      launches.value = LaunchRequest(savedInstanceState.getLong(STATE_LAUNCH_SEQ))
      savedInstanceState.getString(STATE_SHARES)?.let { id ->
        lifecycleScope.launch {
          val pending = withContext(shareIo) { restoreShares(id) }
          pending.forEach(app.shares::offer)
        }
      }
    }
    setContent {
      if (savedInstanceState == null && BuildConfig.DEFAULT_CLIENT == "real") {
        LaunchedEffect(app) {
          app.resumedChallenge.collect { resumed ->
            if (resumed && launches.value == LaunchRequest(1)) {
              launches.value = LaunchRequest(2, link = DeepLink.Connect)
            }
          }
        }
      }
      app.ProvidePictures {
        FastAppRoot(
          app.core, app.pairings, app.shares, app.activities.fronts, launches, window = shareWindow,
          systemDark = isSystemInDarkTheme(),
          onFirstUiReady = { contentReady = true },
        )
      }
    }
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    theme.applyStyle(R.style.Theme_Fast, true)
    val appearance = DevicePreferences.get(this).appearance.state.value
    if (appearance.mode == ThemeMode.System && appearance.palette == ThemePalette.Default) {
      window.setBackgroundDrawableResource(R.color.window_background)
    }
    updateBars()
  }

  private fun updateBars() {
    val mode = DevicePreferences.get(this).appearance.state.value.mode
    systemBars(mode == ThemeMode.Dark || mode == ThemeMode.System &&
      resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
  }

  private fun take(request: LaunchRequest) {
    val share = request.share
    if (share == null) {
      launches.value = request
      return
    }
    if (request.shareCut) Toast.makeText(this, "Only the first ${"%,d".format(LaunchRequest.SHARE_LIMIT)} characters of the shared text were kept.", Toast.LENGTH_LONG).show()
    launches.value = request
    (application as FastApp).shares.offer(Share(share.id, share.text, share.images, shareWindow.id, shareWindow.writing, request.seq))
  }

  override fun reportFullyDrawn() {
    super.reportFullyDrawn()
    window.decorView.post { (application as FastApp).firstFrame.complete(Unit) }
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_DOWN) (application as FastApp).core.touched()
    return super.dispatchTouchEvent(event)
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putLong(STATE_LAUNCH_SEQ, launches.value.seq)
    outState.putString(STATE_WINDOW, shareWindow.id)
    val unstored = (application as FastApp).shares.unstored.filter { it.window == shareWindow.id }
    if (unstored.isNotEmpty()) {
      val id = shareWindow.id
      val records = JSONArray()
      for (share in unstored) records.put(JSONObject().apply {
        put("id", share.id)
        put("text", share.text)
        put("images", JSONArray(share.images.map(Uri::toString)))
        put("into", share.into)
        put("seq", share.seq)
      })
      val dir = applicationContext.cacheDir
      val target = File(dir, "shares-$id")
      val tmp = File(dir, "shares-$id.tmp")
      val saved = runCatching {
        tmp.writeText(records.toString())
        if (!tmp.renameTo(target)) target.writeText(records.toString())
      }.isSuccess
      if (saved) outState.putString(STATE_SHARES, id)
    }
  }

  private fun restoreShares(id: String): List<Share> = runCatching {
    require(UUID.fromString(id).toString() == id && id == shareWindow.id)
    val file = File(cacheDir, "shares-$id")
    val records = JSONArray(file.readText())
    val restored = List(records.length()) { index ->
      val row = records.getJSONObject(index)
      val images = row.getJSONArray("images")
      Share(row.getString("id"), row.getString("text"), List(images.length()) { Uri.parse(images.getString(it)) },
        id, row.optString("into").ifEmpty { null }, row.getLong("seq"))
    }
    file.delete()
    restored
  }.getOrDefault(emptyList())

  private companion object {
    val shareIo = Dispatchers.IO.limitedParallelism(1)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    take(LaunchRequest.from(intent, launches.value.seq + 1))
  }
}

private const val STATE_LAUNCH_SEQ = "launch_seq"
private const val STATE_SHARES = "shares"
private const val STATE_WINDOW = "window"
