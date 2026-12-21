package dev.deepu.fast.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.data.KeystoreLegacyCredentials
import dev.deepu.fast.app.data.KeystoreSecretVault
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.LegacySecrets
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.persist.StoragePaths
import dev.deepu.fast.core.runtime.CoreDispatchers
import dev.deepu.fast.core.runtime.CorePlatform
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.production
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private const val TAG = "T3Core"

internal val reportFailure = CoroutineExceptionHandler { _, failure -> Log.e(TAG, "Core work failed", failure) }

private object AndroidDatabaseFiles : DatabaseFiles {
  override fun delete(path: String) {
    SQLiteDatabase.deleteDatabase(File(path))
  }
}

fun coreScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + reportFailure)

fun corePlatform(
  dir: File,
  legacy: File,
  vault: SecretVault,
  legacySecrets: LegacySecrets?,
  sockets: WireSocketFactory,
  http: HttpTransport,
  scope: CoroutineScope,
  nowMs: () -> Long = System::currentTimeMillis,
  elapsedMs: () -> Long = SystemClock::elapsedRealtime,
): CorePlatform {
  dir.mkdirs()
  return CorePlatform(
    driver = AndroidSQLiteDriver(),
    paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path, legacy.path),
    files = AndroidDatabaseFiles,
    fileExists = { File(it).exists() },
    vault = vault,
    legacySecrets = legacySecrets,
    sockets = sockets,
    http = http,
    scope = scope,
    dispatchers = CoreDispatchers.production(),
    nowMs = nowMs,
    elapsedMs = elapsedMs,
    newId = { UUID.randomUUID().toString() },
    onError = { failure -> Log.e(TAG, "Core reported a failure", failure) },
  )
}

fun realCore(app: Application): T3Core {
  val transport = LazyTransport()
  val databases = app.getDatabasePath("user.db").parentFile ?: app.filesDir
  val core =
    T3Core(
      corePlatform(
        dir = databases,
        legacy = app.getDatabasePath("fast.db"),
        vault = KeystoreSecretVault(app.noBackupFilesDir),
        legacySecrets = KeystoreLegacyCredentials(app.noBackupFilesDir),
        sockets = benchSockets(transport),
        http = transport,
        scope = coreScope(),
      )
    )
  return object : T3Core by core {
    override fun trimMemory(pressure: MemoryPressure) {
      core.trimMemory(pressure)
      if (pressure == MemoryPressure.Low) transport.evictIdleConnections()
    }
  }
}

private class LazyTransport : HttpTransport, WireSocketFactory {
  private val delegate by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { OkHttpTransport.noDelay() }

  override suspend fun execute(request: HttpRequest): HttpResponse = delegate.execute(request)

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket =
    delegate.open(url, headers, listener)
}

private fun benchSockets(delegate: WireSocketFactory): WireSocketFactory {
  if (!BuildConfig.BENCH_BUILD) return delegate
  return WireSocketFactory { url, headers, listener ->
    val socket = delegate.open(url, headers, listener)
    object : WireSocket {
      override fun send(text: String): Boolean = socket.send(text).also { sent -> if (sent) PerfMarks.subscribeSent(text) }

      override fun close() = socket.close()

      override fun cancel() = socket.cancel()
    }
  }
}
