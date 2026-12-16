package dev.deepu.fast.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardsPressTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread, tokenDelayMs = 150)
  private val ref = ThreadRef(EnvironmentId(world.environment), ThreadId(THREAD))
  private lateinit var core: T3Core

  @Before
  fun open() {
    val dir = File(compose.activity.filesDir, "cards-press").apply { deleteRecursively() }
    core = T3Core(corePlatform(dir, File(dir, "fast.db"), MemoryVault(), null, host, host, scope, nowMs = ::realMs, elapsedMs = ::realMs))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking {
      withTimeout(WAIT_MS) {
        core.startup.first { it is Startup.Ready }
        check(core.pair(world.pairingLink) is PairResult.Paired)
      }
    }
    compose.setContent {
      FastThemeProvider {
        ThreadScreen(core, WarmHandles(core), Route.Thread("1", ref), mutableIntStateOf(0), null, {}, {}, {})
      }
    }
  }

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun aPressHeldWhileTheCardChangesAnswersNothing() {
    onHost { world.ask(THREAD, listOf("req-1" to "Run ls?")) }
    awaitNode(hasText("Run ls?"))
    press(hasText("Allow"))
    onHost { world.ask(THREAD, listOf("req-1" to "Run rm -rf build?")) }
    awaitNode(hasText("Run rm -rf build?"))
    release()
    assertFalse(sent(RESPOND))

    compose.onNode(hasText("Allow")).performClick()
    awaitSent(RESPOND)
  }

  @Test
  fun aPressHeldWhileTheRunChangesStopsNothing() {
    compose.onNode(hasSetTextAction()).performTextInput("Go")
    compose.onNode(hasContentDescription("Send")).performClick()
    awaitNode(hasContentDescription("Stop"))
    press(hasContentDescription("Stop"))
    onHost { world.ask(THREAD, emptyList()) }
    val probe = core.thread(ref)
    runBlocking { withTimeout(WAIT_MS) { probe.model.first { it.stop?.run == RunId("$THREAD-run-7") } } }
    probe.close()
    compose.waitForIdle()
    release()
    assertFalse(sent(INTERRUPT))

    compose.onNode(hasContentDescription("Stop")).performClick()
    awaitSent(INTERRUPT)
  }

  private fun press(matcher: SemanticsMatcher) {
    val center = compose.onNode(matcher).fetchSemanticsNode().boundsInRoot.center
    compose.onRoot().performTouchInput { down(Offset(center.x, center.y)) }
    compose.waitForIdle()
  }

  private fun release() {
    compose.onRoot().performTouchInput { up() }
    compose.waitForIdle()
    Thread.sleep(SETTLE_MS)
    compose.waitForIdle()
  }

  private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(WAIT_MS) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

  private fun onHost(block: () -> Unit) = runBlocking(socketThread.coroutineContext.minusKey(Job)) { block() }

  private fun sent(kind: String): Boolean = synchronized(world) { kind in world.ledger.kinds() }

  private fun awaitSent(kind: String) {
    compose.waitUntil(WAIT_MS) { sent(kind) }
    assertTrue(sent(kind))
  }

  private fun realMs(): Long = Instant.now().toEpochMilli()

  private class MemoryVault : SecretVault {
    private val secrets = ConcurrentHashMap<String, String>()

    override suspend fun warm() = Unit

    override suspend fun read(ref: CredentialRef): String? = secrets[ref.key]

    override suspend fun write(ref: CredentialRef, secret: String) {
      secrets[ref.key] = secret
    }

    override suspend fun delete(ref: CredentialRef) {
      secrets.remove(ref.key)
    }

    override suspend fun clear() = secrets.clear()
  }

  private companion object {
    const val THREAD = "thread-3"
    const val RESPOND = "runtime-request.respond"
    const val INTERRUPT = "run.interrupt"
    const val WAIT_MS = 15_000L
    const val SETTLE_MS = 500L
  }
}
