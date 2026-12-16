package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object CoreFactory {
  fun create(app: Application): T3Core {
    val dir = File(app.filesDir, "fake").apply { deleteRecursively() }
    val scope = coreScope()
    val socketThread = fakeSocketThread()
    val host = FakeHost(socketThread).apply { keepsFrames = false }
    val world = FakeWorld(host, socketThread)
    val core = T3Core(corePlatform(dir, File(dir, "fast.db"), MemoryVault(), null, host, host, scope))
    scope.launch {
      core.startup.collect { startup ->
        if (startup is Startup.Ready && core.environments.value.isEmpty()) core.pair(world.pairingLink)
      }
    }
    return core
  }
}

fun fakeSocketThread(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + reportFailure)

private class MemoryVault : SecretVault {
  private val lock = Mutex()
  private val secrets = HashMap<String, String>()

  override suspend fun warm() = Unit

  override suspend fun read(ref: CredentialRef): String? = lock.withLock { secrets[ref.key] }

  override suspend fun write(ref: CredentialRef, secret: String) = lock.withLock { secrets[ref.key] = secret }

  override suspend fun delete(ref: CredentialRef) = lock.withLock { secrets.remove(ref.key); Unit }

  override suspend fun clear() = lock.withLock { secrets.clear() }
}
