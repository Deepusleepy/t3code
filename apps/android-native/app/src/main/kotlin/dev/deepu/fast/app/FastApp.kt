package dev.deepu.fast.app

import android.app.Application
import android.os.SystemClock
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.data.KeystoreCredentialStore
import dev.deepu.fast.core.DefaultFastClient
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.store.Database
import java.io.File
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ClientKind {
  Fake,
  Real;

  companion object {
    fun parse(raw: String?): ClientKind? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
  }
}

private val clientFailures = CoroutineExceptionHandler { _, failure -> Log.e("FastClient", "Background client work failed", failure) }

class FastApp : Application() {
  private var created: FastClient? = null
  private var clientScope: CoroutineScope? = null

  fun client(requested: ClientKind?): FastClient =
    created ?: create(requested ?: ClientKind.parse(BuildConfig.DEFAULT_CLIENT) ?: ClientKind.Fake).also { created = it }

  private fun create(kind: ClientKind): FastClient =
    when (kind) {
      ClientKind.Fake -> fakeClient()
      ClientKind.Real -> realClient()
    }

  private fun realClient(): DefaultFastClient {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + clientFailures).also { clientScope = it }
    val transport by lazy { OkHttpTransport() }
    scope.launch(Dispatchers.IO) { transport }
    return DefaultFastClient(
      openDatabase = { Database.open(AndroidSQLiteDriver(), getDatabasePath(DATABASE_FILE).also { it.parentFile?.mkdirs() }.path) },
      credentials = KeystoreCredentialStore(File(noBackupFilesDir, "credentials.bin")),
      http = HttpTransport { request -> withContext(Dispatchers.IO) { transport.execute(request) } },
      sockets = WireSocketFactory { url, headers, listener -> transport.open(url, headers, listener) },
      deriver = DefaultFeedDeriver(),
      scope = scope,
      monotonicMs = SystemClock::elapsedRealtime,
      wallClockMs = System::currentTimeMillis,
      reportError = { message, failure -> Log.e("FastClient", message, failure) },
    ).also { it.start() }
  }

  fun resetLocalData() {
    clientScope?.cancel()
    clientScope = null
    created = null
    deleteDatabase(DATABASE_FILE)
  }

  private companion object {
    const val DATABASE_FILE = "fast.db"
  }
}
