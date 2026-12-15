package dev.deepu.fast.app

import android.app.Application
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.data.KeystoreCredentialStore
import dev.deepu.fast.app.fake.FakeClient
import dev.deepu.fast.core.DefaultFastClient
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.feed.DefaultFeedDeriver
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.store.Database
import java.io.File
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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

  fun client(requested: ClientKind?): FastClient =
    created ?: create(requested ?: ClientKind.parse(BuildConfig.DEFAULT_CLIENT) ?: ClientKind.Fake).also { created = it }

  fun wake() {
    (created as? DefaultFastClient)?.wake()
  }

  private fun create(kind: ClientKind): FastClient =
    when (kind) {
      ClientKind.Fake -> FakeClient()
      ClientKind.Real -> realClient()
    }

  private fun realClient(): DefaultFastClient {
    val transport = OkHttpTransport()
    return DefaultFastClient(
      db = Database.open(AndroidSQLiteDriver(), getDatabasePath("fast.db").also { it.parentFile?.mkdirs() }.path),
      credentials = KeystoreCredentialStore(File(noBackupFilesDir, "credentials.bin")),
      http = transport,
      sockets = transport,
      deriver = DefaultFeedDeriver(),
      scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + clientFailures),
      nowMs = System::currentTimeMillis,
    ).also { it.start() }
  }
}
