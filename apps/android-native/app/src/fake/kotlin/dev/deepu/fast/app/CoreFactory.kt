package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.fakehost.writeDemo
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object CoreFactory {
  fun create(app: Application): T3Core {
    val dir = File(app.filesDir, "fake").apply { deleteRecursively() }
    val scope = coreScope()
    val socketThread = fakeSocketThread()
    val host = FakeHost(socketThread).apply { keepsFrames = false }
    val gib = 1024L * 1024 * 1024
    val world = FakeWorld(host, socketThread, totalMemoryBytes = 24 * gib, availableMemoryBytes = 8 * gib).apply {
      label = "MacBook Pro"
      files.writeDemo()
      work("thread-5", java.time.Instant.now().minusSeconds(38))
    }
    val blobs = FileBlobs({ world.attachments.transport }, imageDir(app), File(dir, "image-cache"))
    return PairedBeforeReady(T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, installedBuild(app), blobs = blobs)), world.pairingLink, scope)
  }
}

private class PairedBeforeReady(private val core: T3Core, pairingLink: String, scope: CoroutineScope) : T3Core by core {
  private val shown = MutableStateFlow<Startup>(Startup.Loading)
  override val startup: StateFlow<Startup> = shown.asStateFlow()

  init {
    scope.launch {
      core.startup.collect { startup ->
        if (startup is Startup.Ready && core.environments.value.isEmpty()) core.pair(pairingLink)
        shown.value = startup
      }
    }
  }
}

fun fakeSocketThread(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + reportFailure)
