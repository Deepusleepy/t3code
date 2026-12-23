package dev.deepu.fast.app.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.runtime.ForgetResult
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.first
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

  @get:Rule val app = AppRig(compose)

  @Test
  fun aNicknameSavedInSettingsNamesTheHostOnItsThreadRowsToo() {
    app.pair()
    app.show()
    app.waitFor(FakeWorld.LABEL)
    compose.onNode(hasContentDescription("Settings")).performClick()
    app.waitFor { app.shows("Connected", substring = true) }
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onAllNodes(hasSetTextAction())[0].performTextInput("Desk")
    compose.onNode(hasText("Save name")).performClick()
    app.waitFor { app.core.environments.value.single().label == "Desk" }
    compose.onNode(hasText("Use host's name")).assertExists()
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    app.waitFor("Pair a host")
    compose.onAllNodes(hasContentDescription("Back"))[0].performClick()
    app.waitFor { app.shows("Desk") && !app.shows(FakeWorld.LABEL) }
  }

  @Test
  fun forgettingTheOnlyHostTakesItOffThisPhone() {
    app.pair()
    app.show()
    compose.onNode(hasContentDescription("Settings")).performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Forget this host"))
    compose.onNode(hasText("Forget this host")).performClick()
    compose.onNode(hasText("Tap again to forget")).performClick()
    app.waitFor { app.shows("No hosts yet", substring = true) }
    assertEquals(emptyList<Any>(), app.core.environments.value)
  }

  @Test
  fun aForgetThatFailsSaysSoAndItsLeftoversAreFinishedWithoutForgettingAgain() {
    val results = ArrayDeque(listOf(ForgetResult.Failed, ForgetResult.Unfinished))
    val finishes = ArrayDeque(listOf(false, true))
    app.pair()
    val real = app.core
    val core =
      object : T3Core by real {
        override suspend fun forget(environment: EnvironmentId): ForgetResult {
          val result = results.removeFirstOrNull() ?: error("forgotten again")
          if (result != ForgetResult.Failed) real.forget(environment)
          return result
        }

        override suspend fun finishForgetting() = finishes.removeFirst()
      }
    app.show(core = core)
    compose.onNode(hasContentDescription("Settings")).performClick()
    app.waitFor(FakeWorld.LABEL)
    compose.onNode(hasText(FakeWorld.LABEL)).performClick()
    val forget = {
      compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Forget this host"))
      compose.onNode(hasText("Forget this host")).performClick()
      compose.onNode(hasText("Tap again to forget")).performClick()
    }
    forget()
    app.waitFor { app.shows("could not be removed", substring = true) }
    forget()
    app.waitFor("Try again now")
    compose.onNode(hasText("Try again now")).performClick()
    app.waitFor { finishes.size == 1 && app.shows("Try again now") }
    compose.onNode(hasText("Try again now")).performClick()
    app.waitFor { app.shows("No hosts yet", substring = true) }
  }

  @Test
  fun aPairingQrCodeScannedByTheCameraOpensPairingFilledIn() {
    val inner = app.world.pairingLink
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
}
