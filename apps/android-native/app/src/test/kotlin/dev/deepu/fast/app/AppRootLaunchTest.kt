package dev.deepu.fast.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppRootLaunchTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread)

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun aThreadAskedForBeforeItsHostIsPairedOpensWithItsTextOnceTheHostIs() {
    val dir = File(compose.activity.filesDir, "launch").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, File(dir, "fast.db"), InMemoryVault(), null, host, host, scope))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking { withTimeout(WAIT_MS) { core.startup.first { it is Startup.Ready } } }
    val launches = MutableStateFlow(LaunchRequest(1, fakeThreadId = THREAD, autoSend = "hello"))
    compose.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), launches) } }
    compose.waitForIdle()

    runBlocking { withTimeout(WAIT_MS) { check(core.pair(world.pairingLink) is PairResult.Paired) } }
    compose.waitUntil(WAIT_MS) { dispatched().isNotEmpty() }
    assertEquals(listOf(THREAD to "hello"), dispatched())
  }

  private fun dispatched(): List<Pair<String?, String?>> =
    synchronized(world) { world.ledger.committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("threadId") to it.string("text") } }

  private companion object {
    const val THREAD = "thread-3"
    const val WAIT_MS = 15_000L
  }
}
