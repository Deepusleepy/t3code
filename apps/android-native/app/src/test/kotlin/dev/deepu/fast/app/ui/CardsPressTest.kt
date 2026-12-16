package dev.deepu.fast.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
  private val counts = CompositionCounts()

  @Before
  fun open() {
    val dir = File(compose.activity.filesDir, "cards-press").apply { deleteRecursively() }
    core = T3Core(corePlatform(dir, File(dir, "fast.db"), InMemoryVault(), null, host, host, scope, nowMs = ::realMs, elapsedMs = ::realMs))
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
        CompositionLocalProvider(LocalCompositionCountsForTests provides counts) {
          ThreadScreen(core, WarmHandles(core), Route.Thread("1", ref), mutableIntStateOf(0), null, {}, {}, {})
        }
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

    compose.onNode(hasText("Allow")).performClick()
    awaitSent(RESPOND)
    assertEquals(1, count(RESPOND), "the released press sent nothing ahead of the fresh tap")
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

    compose.onNode(hasContentDescription("Stop")).performClick()
    awaitSent(INTERRUPT)
    assertEquals(1, count(INTERRUPT), "the released press stopped nothing ahead of the fresh tap")
  }

  @Test
  fun aStopHeldWhileTheFieldFillsQueuesNothing() {
    onHost { world.ask(THREAD, emptyList()) }
    awaitNode(hasContentDescription("Stop"))
    press(hasContentDescription("Stop"))
    compose.onNode(hasSetTextAction()).performTextInput("private note")
    compose.waitForIdle()
    release()
    compose.onNode(hasSetTextAction()).assert(hasText("private note"))

    compose.onNode(hasContentDescription("Queue message")).performClick()
    compose.waitUntil(WAIT_MS) { "private note" in texts() }
    assertEquals(listOf<String?>("private note"), texts())
    assertFalse(sent(INTERRUPT), "the held Stop neither stopped nor sent")
  }

  @Test
  fun everyCardIsReachableAndTheSelectionStaysWhenAnotherCardLeaves() {
    onHost { world.ask(THREAD, listOf("rq-waiting" to null, "rq-blank" to " ", "rq-deploy" to "Deploy to staging?")) }
    awaitNode(hasText("3 of 3"))
    compose.onNode(hasText("Allow")).assertExists()

    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("2 of 3"))
    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("1 of 3"))
    compose.onNode(hasText("Waiting for the host to send this request")).assertExists()
    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("2 of 3"))

    onHost { world.resolve(THREAD, "rq-waiting") }
    awaitNode(hasText("1 of 2"))
    compose.onNode(hasText("Allow")).assertDoesNotExist()

    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("2 of 2"))
    compose.onNode(hasText("Allow")).performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<String?>("rq-deploy"), synchronized(world) { world.ledger.committed.values.filter { it.string("type") == RESPOND }.map { it.string("requestId") } })
  }

  @Test
  fun aStreamingReplyRecomposesNeitherTheBottomPanelsNorTheComposer() {
    compose.onNode(hasSetTextAction()).performTextInput(LONG_PROMPT)
    compose.onNode(hasContentDescription("Send")).performClick()
    awaitNode(hasContentDescription("Stop"))
    val probe = core.thread(ref)
    fun revisionsAfter(start: Long, count: Int) = runBlocking { withTimeout(WAIT_MS) { probe.model.first { it.revision >= start + count } } }
    revisionsAfter(probe.model.value.revision, 1)
    compose.waitForIdle()
    val panels = counts["BottomPanels"]
    val composer = counts["Composer"]
    val streamed = revisionsAfter(probe.model.value.revision, 3)
    compose.waitForIdle()
    probe.close()
    assertTrue(streamed.stop != null, "the reply was still streaming at the end of the window")
    assertEquals(panels to composer, counts["BottomPanels"] to counts["Composer"], "tokens arrived and the bottom of the screen stayed put")

    compose.onNode(hasSetTextAction()).performTextInput("x")
    compose.waitForIdle()
    assertTrue(counts["Composer"] > composer, "the count sees a composition the composer does need")
  }

  private fun press(matcher: SemanticsMatcher) {
    val center = compose.onNode(matcher).fetchSemanticsNode().boundsInRoot.center
    compose.onRoot().performTouchInput { down(Offset(center.x, center.y)) }
    compose.waitForIdle()
  }

  private fun release() {
    compose.onRoot().performTouchInput { up() }
    compose.waitForIdle()
  }

  private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(WAIT_MS) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

  private fun onHost(block: () -> Unit) = runBlocking(socketThread.coroutineContext.minusKey(Job)) { block() }

  private fun sent(kind: String): Boolean = count(kind) > 0

  private fun count(kind: String): Int = synchronized(world) { world.ledger.kinds().count { it == kind } }

  private fun texts(): List<String?> = synchronized(world) { world.ledger.texts() }

  private fun awaitSent(kind: String) {
    compose.waitUntil(WAIT_MS) { sent(kind) }
    assertTrue(sent(kind))
  }

  private fun realMs(): Long = Instant.now().toEpochMilli()

  private companion object {
    const val THREAD = "thread-3"
    const val RESPOND = "runtime-request.respond"
    const val INTERRUPT = "run.interrupt"
    const val WAIT_MS = 15_000L
    const val LONG_PROMPT = "Walk me through every screen that changed and why it changed."
  }
}
