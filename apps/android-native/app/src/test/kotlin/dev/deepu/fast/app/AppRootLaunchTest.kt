package dev.deepu.fast.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import java.io.File
import kotlinx.coroutines.CompletableDeferred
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
  fun quickTapShowsReadyMessagesInTheNextFrame() = framesToMessages(tap = true)

  @Test
  fun pairedLinkShowsReadyMessagesInTheNextFrame() = framesToMessages(tap = false)

  private fun framesToMessages(tap: Boolean) {
    val core = readyCore()
    pair(core)
    val row = runBlocking { withTimeout(WAIT_MS) { core.threads.first { it.rows.isNotEmpty() }.rows.first() } }
    val launches = MutableStateFlow(LaunchRequest(1))
    var opened: ThreadHandle? = null
    val observed =
      object : T3Core by core {
        override fun thread(ref: ThreadRef) = core.thread(ref).also { opened = it }
      }
    compose.setContent { FastThemeProvider { FastAppRoot(observed, mutableIntStateOf(0), launches) } }
    compose.waitForIdle()
    compose.mainClock.autoAdvance = false
    if (tap) {
      compose.onNode(hasText(checkNotNull(row.title))).performTouchInput {
        down(center)
        advanceEventTime(1)
        up()
      }
    } else {
      compose.runOnIdle { launches.value = LaunchRequest(2, thread = row.ref) }
    }
    compose.waitForIdle()
    var frames = 0
    while (opened == null && frames < 3) {
      compose.mainClock.advanceTimeByFrame()
      frames++
    }
    val model = runBlocking { withTimeout(WAIT_MS) { checkNotNull(opened).model.first { it.status == ThreadStatus.Current } } }
    val prompt = model.rows.filterIsInstance<UserMessageRow>().last().text
    while (!shows(prompt) && frames < 4) {
      compose.mainClock.advanceTimeByFrame()
      frames++
    }
    val prompts = compose.onAllNodes(hasText(prompt))
    val firstBounds = prompts.fetchSemanticsNodes().map { it.boundsInRoot }
    assertEquals(false, firstBounds.isEmpty())
    compose.mainClock.advanceTimeByFrame()
    assertEquals(firstBounds, prompts.fetchSemanticsNodes().map { it.boundsInRoot })
    assertEquals(1, frames)
  }

  @Test
  fun aThreadAskedForBeforeItsHostIsPairedOpensWithItsTextOnceTheHostIs() {
    val core = readyCore()
    val launches = MutableStateFlow(LaunchRequest(1, fakeThreadId = THREAD, autoSend = "hello"))
    compose.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), launches) } }
    compose.waitForIdle()

    pair(core)
    compose.waitUntil(WAIT_MS) { dispatched().isNotEmpty() }
    assertEquals(listOf(THREAD to "hello"), dispatched())
  }

  @Test
  fun aThreadAskedForBeforeItsHostIsPairedStillOpensAfterTheScreenIsRecreated() {
    val core = readyCore()
    val launches = MutableStateFlow(LaunchRequest(1, fakeThreadId = THREAD, autoSend = "hello"))
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), launches) } }
    compose.waitForIdle()

    launches.value = LaunchRequest(1)
    restore.emulateSavedInstanceStateRestore()
    pair(core)
    compose.waitUntil(WAIT_MS) { dispatched().isNotEmpty() }
    assertEquals(listOf(THREAD to "hello"), dispatched())
  }

  @Test
  fun aLinkToAThreadOnAHostThatIsNotPairedSaysSoAndKeepsSayingItAfterRecreation() {
    val core = readyCore()
    pair(core)
    val elsewhere = ThreadRef(EnvironmentId("env-elsewhere"), ThreadId("thread-elsewhere"))
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1, thread = elsewhere))) } }
    compose.waitUntil(WAIT_MS) { shows(HOST_NOT_PAIRED) }

    restore.emulateSavedInstanceStateRestore()
    compose.waitForIdle()
    assertEquals(true, shows(HOST_NOT_PAIRED))
  }

  @Test
  fun aFirstPairingThatFinishesWhileTheScreenIsRecreatedLandsOnHomeWithOneHost() {
    val exchange = CompletableDeferred<Unit>()
    val held = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) exchange.await()
      host.execute(request)
    }
    val core = readyCore(held)
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.onNode(hasSetTextAction()).performTextInput(world.pairingLink)
    compose.onNode(hasText("Pair")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }

    restore.emulateSavedInstanceStateRestore()
    exchange.complete(Unit)
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
    compose.waitUntil(WAIT_MS) { !shows("Add environment") }
    assertEquals(true, shows("Fast"))
    assertEquals(1, core.environments.value.size)
  }

  private fun readyCore(http: HttpTransport = host): T3Core {
    val dir = File(compose.activity.filesDir, "launch").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, File(dir, "fast.db"), InMemoryVault(), null, host, http, scope))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking { withTimeout(WAIT_MS) { core.startup.first { it is Startup.Ready } } }
    return core
  }

  private fun pair(core: T3Core) = runBlocking { withTimeout(WAIT_MS) { check(core.pair(world.pairingLink) is PairResult.Paired) } }

  private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

  private fun dispatched(): List<Pair<String?, String?>> =
    synchronized(world) { world.ledger.committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("threadId") to it.string("text") } }

  private companion object {
    const val THREAD = "thread-3"
    const val HOST_NOT_PAIRED = "Host not paired"
    const val WAIT_MS = 15_000L
  }
}
