package dev.deepu.fast.app.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.ForgetResult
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsFlowTest {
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
  fun aNicknameSavedInSettingsNamesTheHostOnItsThreadRowsToo() {
    val core = pairedCore()
    show(core)
    compose.waitUntil(WAIT_MS) { shows(FakeWorld.LABEL) }
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Connected", substring = true) }
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onAllNodes(hasSetTextAction())[0].performTextInput("Desk")
    compose.onNode(hasText("Save name")).performClick()
    compose.waitUntil(WAIT_MS) { core.environments.value.single().label == "Desk" }
    compose.onNode(hasText("Use host's name")).assertExists()
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    compose.waitUntil(WAIT_MS) { shows("Pair a host") }
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    compose.waitUntil(WAIT_MS) { shows("Desk") && !shows(FakeWorld.LABEL) }
  }

  @Test
  fun forgettingTheOnlyHostTakesItOffThisPhone() {
    val core = pairedCore()
    show(core)
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows(FakeWorld.LABEL) }
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Forget this host"))
    compose.onNode(hasText("Forget this host")).performClick()
    compose.onNode(hasText("Tap again to forget")).performClick()
    compose.waitUntil(WAIT_MS) { shows("No hosts yet", substring = true) }
    assertEquals(emptyList<Any>(), core.environments.value)
  }

  @Test
  fun aForgetThatFailsSaysSoAndItsLeftoversAreFinishedWithoutForgettingAgain() {
    val results = ArrayDeque(listOf(ForgetResult.Failed, ForgetResult.Unfinished))
    val finishes = ArrayDeque(listOf(false, true))
    val real = pairedCore()
    val core =
      object : T3Core by real {
        override suspend fun forget(environment: EnvironmentId): ForgetResult {
          val result = results.removeFirstOrNull() ?: error("forgotten again")
          if (result != ForgetResult.Failed) real.forget(environment)
          return result
        }

        override suspend fun finishForgetting() = finishes.removeFirst()
      }
    show(core)
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows(FakeWorld.LABEL) }
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    val forget = {
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Forget this host"))
      compose.onNode(hasText("Forget this host")).performClick()
      compose.onNode(hasText("Tap again to forget")).performClick()
    }
    forget()
    compose.waitUntil(WAIT_MS) { shows("could not be removed", substring = true) }
    forget()
    compose.waitUntil(WAIT_MS) { shows("Try again now") }
    compose.onNode(hasText("Try again now")).performClick()
    compose.waitUntil(WAIT_MS) { finishes.size == 1 && shows("Try again now") }
    compose.onNode(hasText("Try again now")).performClick()
    compose.waitUntil(WAIT_MS) { shows("No hosts yet", substring = true) }
  }

  @Test
  fun aPairingQrCodeScannedByTheCameraOpensPairingFilledIn() {
    val inner = world.pairingLink
    val scanned = Intent(Intent.ACTION_VIEW, Uri.parse("t3code://pair?pairingUrl=" + Uri.encode(inner)))
    assertEquals(inner, LaunchRequest.from(scanned, 1).pairingUrl)
    assertNull(LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://threads/x?pairingUrl=" + Uri.encode(inner))), 2).pairingUrl)
  }

  @Test
  fun theLicensesListEveryShippedLibraryWithItsLicenseText() {
    val all = Licenses.from(compose.activity.assets)
    assertEquals("T3 Code", all.first().name)
    assertTrue(all.first().text.orEmpty().startsWith("MIT License"))
    val ui = all.single { it.name == "androidx.compose.ui:ui-android" }
    assertTrue(ui.licenses.contains("Apache"))
    assertTrue(ui.text.orEmpty().startsWith("Apache License"))
    assertTrue(all.any { it.name == "org.jetbrains.kotlin:kotlin-stdlib" && it.text != null })
    assertTrue(all.all { it.licenses.isNotBlank() && it.text != null })
  }

  private fun pairedCore(): T3Core {
    val dir = File(compose.activity.filesDir, "settings").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }))
    core.start()
    core.lifecycle(AppLifecycle.Foreground)
    runBlocking {
      withTimeout(WAIT_MS) {
        core.startup.first { it is Startup.Ready }
        check(core.pair(world.pairingLink) is PairResult.Paired)
        core.threads.first { it.rows.isNotEmpty() }
      }
    }
    return core
  }

  private fun show(core: T3Core) {
    val pairings = Pairings(core, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(core, pairings, Shares(core, { null }, scope), mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1))) } }
    compose.waitForIdle()
  }

  private fun shows(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

  private companion object {
    const val WAIT_MS = 15_000L
  }
}
