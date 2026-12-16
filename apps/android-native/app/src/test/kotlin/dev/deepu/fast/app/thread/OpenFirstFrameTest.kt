package dev.deepu.fast.app.thread

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpenFirstFrameTest {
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
  fun aTapOpensTheThreadSoItsFirstFrameShowsItsMessages() {
    val core = HandleLog(readyCore())
    val launches = MutableStateFlow(LaunchRequest(1))
    compose.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), launches) } }
    compose.waitUntil(WAIT_MS) { shows(TITLE) }

    compose.mainClock.autoAdvance = false
    compose.onNodeWithText(TITLE).performClick()
    compose.waitForIdle()
    val opened = core.openedBeforeTheNextFrame()

    compose.mainClock.advanceTimeByFrame()
    assertFirstFrameShows(opened)
  }

  @Test
  fun aLinkOpensTheThreadSoItsFirstFrameShowsItsMessages() {
    val core = HandleLog(readyCore())
    val launches = MutableStateFlow(LaunchRequest(1))
    compose.setContent { FastThemeProvider { FastAppRoot(core, mutableIntStateOf(0), launches) } }
    compose.waitUntil(WAIT_MS) { shows(TITLE) }

    compose.mainClock.autoAdvance = false
    launches.value = LaunchRequest(2, thread = ThreadRef(core.environments.value.single().id, ThreadId(THREAD)))
    compose.waitForIdle()
    val opened = core.openedBeforeTheNextFrame()

    compose.mainClock.advanceTimeByFrame()
    assertFirstFrameShows(opened)
  }

  private fun assertFirstFrameShows(model: ThreadModel) {
    val last = model.rows.filterIsInstance<UserMessageRow>().last().text
    assertEquals("Loading messages on the first frame", false, shows("Loading messages"))
    assertEquals("the newest message on the first frame", true, shows(last))
  }

  private fun HandleLog.openedBeforeTheNextFrame(): ThreadModel {
    val handle = runBlocking { withTimeoutOrNull(OPEN_MS) { opened.first { handles -> handles.any { it.ref.threadId.value == THREAD } } } }
    assertNotNull("the thread was opened before the frame that shows it", handle)
    val thread = handle!!.single { it.ref.threadId.value == THREAD }
    return runBlocking { withTimeout(WAIT_MS) { thread.model.first { it.rows.isNotEmpty() } } }
  }

  private fun readyCore(): T3Core {
    val dir = File(compose.activity.filesDir, "open").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, File(dir, "fast.db"), InMemoryVault(), null, host, host, scope))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking {
      withTimeout(WAIT_MS) { core.startup.first { it is Startup.Ready } }
      withTimeout(WAIT_MS) { check(core.pair(world.pairingLink) is PairResult.Paired) }
    }
    return core
  }

  private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

  private class HandleLog(private val core: T3Core) : T3Core by core {
    val opened = MutableStateFlow<List<ThreadHandle>>(emptyList())

    override fun thread(ref: ThreadRef): ThreadHandle = core.thread(ref).also { handle -> opened.update { it + handle } }
  }

  private companion object {
    const val THREAD = "thread-3"
    const val TITLE = "Retry failed sends"
    const val OPEN_MS = 2_000L
    const val WAIT_MS = 15_000L
  }
}
