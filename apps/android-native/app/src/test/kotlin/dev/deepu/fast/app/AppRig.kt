package dev.deepu.fast.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.CompositionCounts
import dev.deepu.fast.app.ui.LocalCompositionCountsForTests
import dev.deepu.fast.core.ThreadRef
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.rules.ExternalResource

fun T3Core.startInFront() {
  start()
  lifecycle(AppLifecycle.Foreground)
  runBlocking { withTimeout(AppRig.WAIT_MS) { startup.first { it is Startup.Ready } } }
}

fun T3Core.pairNow(world: FakeWorld) = runBlocking { withTimeout(AppRig.WAIT_MS) { check(pair(world.pairingLink) is PairResult.Paired) } }

/** The whole app paired with a fake host, for tests that use it as a person does. */
class AppRig(private val compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>) : ExternalResource() {
  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  val host = FakeHost(socketThread).apply { keepsFrames = false }
  val world = FakeWorld(host, socketThread)
  lateinit var core: T3Core
    private set

  override fun after() {
    scope.cancel()
    socketThread.cancel()
  }

  fun pair(title: String = FakeWorld.TITLES.first()): ThreadRef {
    val dir = File(compose.activity.filesDir, "rig").apply { deleteRecursively() }
    core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }))
    core.startInFront()
    core.pairNow(world)
    waitForCore { core.threads.value.rows.any { it.title == title } }
    return refOf(title)
  }

  fun refOf(title: String): ThreadRef = core.threads.value.rows.first { it.title == title }.ref

  fun show(counts: CompositionCounts? = null, core: T3Core = this.core, dark: Boolean = false) {
    compose.setContent {
      CompositionLocalProvider(LocalCompositionCountsForTests provides counts) {
        FastThemeProvider(dark) { FastAppRoot(core, Pairings(core, scope), Shares(core, { null }, scope), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) }
      }
    }
  }

  fun shows(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring)).fetchSemanticsNodes().isNotEmpty()

  fun waitFor(text: String) = waitFor { shows(text) }

  fun waitFor(condition: () -> Boolean) = compose.waitUntil(WAIT_MS, condition)

  /** Waits on the core alone, so a test that holds the clock of the screen keeps it. */
  fun waitForCore(condition: () -> Boolean) = runBlocking {
    withTimeout(WAIT_MS) { while (!condition()) delay(5) }
  }

  /** What the host took, without the visits every opened thread leaves. */
  fun committed(): List<String?> =
    synchronized(world) { world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" && it != "message.dispatch" } }

  companion object {
    const val WAIT_MS = 15_000L
  }
}
