package t3.perf.compose

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class PerfApp : Application() {
  val state: AppState by lazy { AppState(this) }
}

/**
 * Launch extras (all optional):
 *  - `pairingUrl`: `http://host:port/#token=<credential>`; pairs once, then the saved session is reused.
 *    Also as a link: `t3perfcompose://connections/new?pairingUrl=<encoded>` (the harness's form).
 *  - `threadId`: open this thread; or a link `t3perfcompose://threads/<environmentId>/<threadId>`.
 *  - `restoreLastThread` (boolean): reopen the last open thread from SQLite on cold start.
 *  - `hermes` (boolean): run the headless-Hermes spike alongside (see HermesSpike).
 */
class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val t0 = SystemClock.elapsedRealtimeNanos()
    val state = (application as PerfApp).state
    val firstLaunch = savedInstanceState == null
    if (firstLaunch && intent.getBooleanExtra("hermes", false)) HermesSpike.enabled = true
    if (state.threads.isEmpty()) state.loadHomeFromStore()
    if (firstLaunch) {
      val target = threadFrom(intent)
        ?: if (intent.getBooleanExtra("restoreLastThread", false)) state.lastThreadId() else null
      target?.let { state.openThread(it) }
    } else if (state.timelineThreadId == null) {
      // Recreated after the system killed the process: restore the screen the user left, from SQLite.
      savedInstanceState?.getString(OPEN_THREAD)?.let { state.openThread(it) }
    }
    setContent { App(state) }
    Perf.info(
      "onCreate ${AppState.ms(t0)} ms, ${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()} ms since process start",
    )
    if (HermesSpike.enabled && firstLaunch) HermesSpike.start(applicationContext)
    state.startSync(intent.getStringExtra("pairingUrl") ?: pairingFrom(intent.data))
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    (application as PerfApp).state.timelineThreadId?.let { outState.putString(OPEN_THREAD, it) }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val state = (application as PerfApp).state
    (intent.getStringExtra("pairingUrl") ?: pairingFrom(intent.data))?.let { state.startSync(it) }
    threadFrom(intent)?.let { state.openThread(it) }
  }

  private fun threadFrom(intent: Intent): String? =
    intent.getStringExtra("threadId")
      ?: intent.data?.takeIf { it.host == "threads" || it.host == "thread" }?.lastPathSegment

  private fun pairingFrom(data: Uri?): String? = when (data?.host) {
    "connections" -> data.getQueryParameter("pairingUrl")
    "pair" -> data.getQueryParameter("url")
    else -> null
  }

  private companion object {
    const val OPEN_THREAD = "openThread"
  }
}
