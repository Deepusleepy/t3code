package dev.deepu.fast.app.pair

import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairingFlowTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread)
  private val exchanges = CopyOnWriteArrayList<String>()
  private var exchange: (suspend () -> Unit)? = null
  private val opened = CopyOnWriteArrayList<ThreadRef>()
  private val launches = MutableStateFlow(LaunchRequest(1))
  private val core by lazy(::readyCore)
  private val pairings by lazy { Pairings(core, scope) }

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun aLinkFromAnotherAppShowsWhereItsCodeGoesAndSpendsItOnlyWhenTheUserSaysSo() {
    launches.value = LaunchRequest(1, pairingUrl = "https://app.t3.codes/pair?host=${FakeWorld.ORIGIN}#token=${FakeWorld.CODE}")
    show()
    compose.waitUntil(WAIT_MS) { shows("The code goes to ${FakeWorld.ORIGIN}") }
    compose.waitForIdle()
    assertEquals(emptyList<String>(), exchanges)

    pressPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() && !showsForm() }
    assertEquals(listOf("${FakeWorld.ORIGIN}/oauth/token"), exchanges)
  }

  @Test
  fun theOneTimeCodeNeverReachesSavedState() {
    launches.value = LaunchRequest(1, pairingUrl = world.pairingLink)
    val registry = SaveableStateRegistry(emptyMap()) { true }
    compose.setContent { CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { Root() } }
    compose.waitUntil(WAIT_MS) { shows("The code goes to ${FakeWorld.ORIGIN}") }

    val saved = compose.runOnIdle { registry.performSave().toString() }
    assertTrue(saved, "pair" in saved)
    assertFalse(saved, FakeWorld.CODE in saved)
  }

  @Test
  fun aLinkToAThreadOnAHostNotPairedYetOpensThatThreadOnceTheHostIs() {
    launches.value = LaunchRequest(1, thread = THREAD)
    val restore = StateRestorationTester(compose)
    restore.setContent { Root() }
    compose.waitUntil(WAIT_MS) { shows("Host not paired") }
    tap("Pair a host")

    restore.emulateSavedInstanceStateRestore()
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { opened.isNotEmpty() }
    assertEquals(listOf(THREAD), opened.distinct())
  }

  @Test
  fun aLinkFollowedInsideTheAppKeepsTheScreenItCameFromBehindIt() {
    pairNow()
    show()
    compose.onNode(hasText("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Pair a host") }

    compose.runOnIdle { launches.value = LaunchRequest(2, thread = THREAD) }
    compose.waitUntil(WAIT_MS) { opened.isNotEmpty() && !shows("Pair a host") }
    back()
    compose.waitUntil(WAIT_MS) { shows("Pair a host") }
  }

  @Test
  fun anAttemptLeftBehindTellsHowItEndedAndKeepsNoCode() {
    pairNow()
    show()
    val refused = CompletableDeferred<Unit>()
    exchange = {
      refused.await()
      throw java.io.IOException("exchange refused")
    }
    compose.onNode(hasContentDescription("Pair a host")).performClick()
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }
    back()
    compose.waitUntil(WAIT_MS) { !showsForm() }

    refused.complete(Unit)
    compose.waitUntil(WAIT_MS) {
      compose.waitForIdle()
      ShadowToast.getTextOfLatestToast().orEmpty().startsWith("Pairing did not finish.")
    }
    compose.runOnIdle { assertTrue(pairings.isBlank) }
  }

  @Test
  fun aSecondLinkThatArrivesMidAttemptStaysToBeAnswered() {
    val granted = CompletableDeferred<Unit>()
    exchange = { granted.await() }
    show()
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }
    compose.runOnIdle { launches.value = LaunchRequest(2, pairingUrl = "http://192.168.1.20:3773/pair#token=second") }
    granted.complete(Unit)

    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() && !shows("Pairing…") }
    compose.waitForIdle()
    assertTrue(shows("The code goes to http://192.168.1.20:3773"))
    assertEquals("Paired with ${FakeWorld.LABEL}", ShadowToast.getTextOfLatestToast())
    back()
    compose.waitUntil(WAIT_MS) { !showsForm() }
  }

  @Test
  fun aRefusedCameraLeavesAWayToAllowItAndTheFormToTypeIn() {
    shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    val refusing =
      object : ActivityResultRegistryOwner {
        override val activityResultRegistry =
          object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
              dispatchResult(requestCode, false)
            }
          }
      }
    compose.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides refusing) { Root() } }
    tap("Scan QR code")
    compose.waitUntil(WAIT_MS) { shows("Open Android settings") }
    tap("Type it instead")
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
  }

  @Composable
  private fun Root() = FastThemeProvider { FastAppRoot(core, pairings, mutableIntStateOf(0), launches, automation = false) }

  private fun show() {
    core
    compose.setContent { Root() }
    compose.waitForIdle()
  }

  private fun pasteAndPair() {
    compose.onNode(hasContentDescription("Address")).performScrollTo().performTextInput(world.pairingLink)
    compose.onNode(hasContentDescription("Address")).assertTextEquals(FakeWorld.ORIGIN)
    compose.onNode(hasContentDescription("Code")).assertTextEquals(FakeWorld.CODE)
    pressPair()
  }

  private fun pressPair() = compose.onNode(hasText("Pair")).performScrollTo().performClick()

  private fun tap(text: String) = compose.onNode(hasText(text) and hasClickAction()).performClick()

  private fun back() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }

  private fun showsForm() = compose.onAllNodes(hasContentDescription("Address")).fetchSemanticsNodes().isNotEmpty()

  private fun shows(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

  private fun pairNow() {
    runBlocking { withTimeout(WAIT_MS) { check(core.pair(world.pairingLink) is PairResult.Paired) } }
    exchanges.clear()
  }

  private fun readyCore(): T3Core {
    val dir = File(compose.activity.filesDir, "pairing").apply { deleteRecursively() }
    val http = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) {
        exchanges += request.url
        exchange?.invoke()
      }
      host.execute(request)
    }
    val real = T3Core(corePlatform(dir, InMemoryVault(), host, http, scope, { "test" }))
    real.start()
    real.lifecycle(AppLifecycle.Foreground)
    runBlocking { withTimeout(WAIT_MS) { real.startup.first { it is Startup.Ready } } }
    return object : T3Core by real {
      override fun thread(ref: ThreadRef) = real.thread(ref).also { opened += ref }
    }
  }

  private companion object {
    val THREAD = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-3"))
    const val WAIT_MS = 15_000L
  }
}
