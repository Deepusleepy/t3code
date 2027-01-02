package dev.deepu.fast.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.TrafficStats
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.sqlite.SQLiteDriver
import dev.deepu.fast.app.data.AndroidProofKeys
import dev.deepu.fast.app.data.KeystoreSecretVault
import dev.deepu.fast.app.data.WalAndroidSQLiteDriver
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.OkHttpTransport
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.persist.CacheBudget
import dev.deepu.fast.core.persist.DatabaseFiles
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
  vault: SecretVault,
  sockets: WireSocketFactory,
  http: HttpTransport,
  scope: CoroutineScope,
  appBuild: () -> String,
  nowMs: () -> Long = System::currentTimeMillis,
  elapsedMs: () -> Long = SystemClock::elapsedRealtime,
  proofKeys: ProofKeys = SealedProofKeys(vault),
  blobs: Blobs = Blobs.NONE,
  driver: SQLiteDriver = WalAndroidSQLiteDriver(),
  screenOn: () -> Boolean = { false },
  cacheBudget: CacheBudget = CacheBudget(),
): CorePlatform {
  return CorePlatform(
    driver = object : SQLiteDriver by driver {
      override fun open(fileName: String): androidx.sqlite.SQLiteConnection {
        dir.mkdirs()
        return driver.open(fileName)
      }
    },
    paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path),
    files = AndroidDatabaseFiles,
    fileExists = { File(it).exists() },
    vault = vault,
    proofKeys = proofKeys,
    sockets = sockets,
    http = http,
    scope = scope,
    dispatchers = CoreDispatchers.production(),
    nowMs = nowMs,
    elapsedMs = elapsedMs,
    newId = { UUID.randomUUID().toString() },
    onError = { failure -> Log.e(TAG, "Core reported a failure", failure) },
    appBuild = appBuild,
    receivedBytes = { TrafficStats.getUidRxBytes(Process.myUid()) },
    blobs = blobs,
    screenOn = screenOn,
    cacheBudget = cacheBudget,
  )
}

/** Changes with every install or update of this app, so nothing a previous build's readers stored is trusted. */
fun installedBuild(app: Application): () -> String = { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime.toString() }

/** Where prepared images wait until core takes them, and stay while any image names them. */
fun imageDir(app: Application): File = File(app.applicationInfo.dataDir, "no_backup/images")

fun realCore(app: Application): T3Core {
  val transport = (app as? FastApp)?.transport ?: LazyTransport()
  val databases = File(app.applicationInfo.dataDir, "databases")
  val core =
    T3Core(
      corePlatform(
        dir = databases,
        vault = KeystoreSecretVault { app.noBackupFilesDir },
        proofKeys = AndroidProofKeys(),
        sockets = PerfMarks.sockets(transport),
        http = transport,
        scope = coreScope(),
        appBuild = installedBuild(app),
        blobs = FileBlobs(transport::okHttp, imageDir(app), File(app.applicationInfo.dataDir, "cache/images")),
        screenOn = { app.getSystemService(PowerManager::class.java)?.isInteractive == true },
        cacheBudget = CacheBudget(coalesceMs = 1_500L),
      )
    )
  return AndroidCore(core, transport)
}

internal class AndroidCore(private val core: T3Core, private val transport: LazyTransport) : T3Core by core {
  override val runtime get() = core.runtime

  override fun trimMemory(pressure: MemoryPressure) {
    core.trimMemory(pressure)
    if (pressure == MemoryPressure.Low) transport.evictIdleConnections()
  }
}

internal class LazyTransport : HttpTransport, WireSocketFactory {
  private val client = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { OkHttpTransport.noDelay { NetworkMonitor.conserveData } }
  private val delegate by client

  val okHttp: OkHttpTransport
    get() = delegate

  fun evictIdleConnections() {
    if (client.isInitialized()) delegate.evictIdleConnections()
  }

  override suspend fun execute(request: HttpRequest): HttpResponse = delegate.execute(request)

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket =
    delegate.open(url, headers, listener)
}
