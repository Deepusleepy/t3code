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
 *  - `threadId`: open this thread; or data `t3perfcompose://thread/<id>`.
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
    }
    setContent { App(state) }
    Perf.info(
      "onCreate ${AppState.ms(t0)} ms, ${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()} ms since process start",
    )
    if (HermesSpike.enabled && firstLaunch) HermesSpike.start(applicationContext)
    state.startSync(intent.getStringExtra("pairingUrl") ?: pairingFrom(intent.data))
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val state = (application as PerfApp).state
    intent.getStringExtra("pairingUrl")?.let { state.startSync(it) }
    threadFrom(intent)?.let { state.openThread(it) }
  }

  private fun threadFrom(intent: Intent): String? =
    intent.getStringExtra("threadId") ?: intent.data?.takeIf { it.host == "thread" }?.lastPathSegment

  private fun pairingFrom(data: Uri?): String? = data?.takeIf { it.host == "pair" }?.getQueryParameter("url")
}
