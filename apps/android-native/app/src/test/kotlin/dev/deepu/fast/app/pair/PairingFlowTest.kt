package dev.deepu.fast.app.pair

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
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
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
  private val awayHost = FakeHost(socketThread).apply { keepsFrames = false }
  private val awayWorld = FakeWorld(awayHost, socketThread, environment = AWAY_THREAD.environmentId.value, origin = AWAY)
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
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Environments") }

    compose.runOnIdle { launches.value = LaunchRequest(2, thread = THREAD) }
    compose.waitUntil(WAIT_MS) { opened.isNotEmpty() && !shows("Environments") }
    back()
    compose.waitUntil(WAIT_MS) { shows("Environments") }
  }

  @Test
  fun backFromAThreadPairedForByItsLinkReturnsToTheScreenTheLinkWasFollowedFrom() {
    pairNow()
    show()
    compose.onNode(hasContentDescription("Settings")).performClick()
    compose.waitUntil(WAIT_MS) { shows("Environments") }
    compose.runOnIdle { launches.value = LaunchRequest(2, thread = AWAY_THREAD) }
    compose.waitUntil(WAIT_MS) { shows("Host not paired") }
    tap("Pair a host")
    pasteAndPair(awayWorld)
    compose.waitUntil(WAIT_MS) { AWAY_THREAD in opened && !showsForm() }
    back()
    compose.waitUntil(WAIT_MS) { shows("Environments") && !shows("Host not paired") }
  }

  @Test
  fun aLinkLeftWaitingFurtherBackStaysOutOfAPairingStartedLater() {
    pairNow()
    show()
    compose.runOnIdle { launches.value = LaunchRequest(2, thread = AWAY_THREAD) }
    compose.waitUntil(WAIT_MS) { shows("Host not paired") }
    compose.runOnIdle { launches.value = LaunchRequest(3, thread = THREAD) }
    compose.waitUntil(WAIT_MS) { THREAD in opened && !shows("Host not paired") }
    compose.runOnIdle { launches.value = LaunchRequest(4, pairingUrl = awayWorld.pairingLink) }
    compose.waitUntil(WAIT_MS) { showsForm() }
    pressPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.size == 2 && !showsForm() }
    compose.waitForIdle()
    assertFalse(AWAY_THREAD in opened)
  }

  @Test
  fun aPairingLinkFollowedFromAWaitingThreadLinkOpensThatThread() {
    show()
    compose.runOnIdle { launches.value = LaunchRequest(2, thread = AWAY_THREAD) }
    compose.waitUntil(WAIT_MS) { shows("Host not paired") }
    compose.runOnIdle { launches.value = LaunchRequest(3, pairingUrl = world.pairingLink) }
    compose.waitUntil(WAIT_MS) { showsForm() }
    pressPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.size == 1 && shows("Host not paired") }
    compose.runOnIdle { launches.value = LaunchRequest(4, pairingUrl = awayWorld.pairingLink) }
    compose.waitUntil(WAIT_MS) { showsForm() }
    pressPair()
    compose.waitUntil(WAIT_MS) { opened.isNotEmpty() }
    assertEquals(listOf(AWAY_THREAD), opened.distinct())
  }

  @Test
  fun anAttemptCanBeCancelledAndTheFormUsedAgain() {
    exchange = { awaitCancellation() }
    show()
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }
    compose.onNode(hasText("Cancel")).performScrollTo().performClick()
    compose.waitUntil(WAIT_MS) { !shows("Pairing…") }
    assertTrue(core.environments.value.isEmpty())
    exchange = null
    pressPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() && !showsForm() }
  }

  @Test
  fun anAttemptThatEndsInTheBackgroundIsToldOnReturn() {
    pairNow()
    show()
    val refused = CompletableDeferred<Unit>()
    exchange = {
      refused.await()
      throw java.io.IOException("exchange refused")
    }
    compose.onNode(hasContentDescription("Groups and actions")).performClick()
    tap("Pair a host")
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { shows("Pairing…") }
    back()
    compose.waitUntil(WAIT_MS) { !showsForm() }
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    refused.complete(Unit)
    val until = System.nanoTime() + WAIT_MS * 1_000_000
    while (pairings.attempt != null && System.nanoTime() < until) shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
    assertEquals(null, pairings.attempt)
    assertEquals(null, ShadowToast.getTextOfLatestToast())
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    compose.waitUntil(WAIT_MS) {
      compose.waitForIdle()
      ShadowToast.getTextOfLatestToast().orEmpty().startsWith("Pairing did not finish.")
    }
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
    compose.onNode(hasContentDescription("Groups and actions")).performClick()
    tap("Pair a host")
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
    compose.waitUntil(WAIT_MS) { shows("Still pairing with ${FakeWorld.ORIGIN}", substring = true) }
    granted.complete(Unit)

    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() && !shows("Pairing…") }
    compose.waitForIdle()
    assertTrue(shows("The code goes to http://192.168.1.20:3773"))
    assertEquals("Paired with ${FakeWorld.LABEL}", ShadowToast.getTextOfLatestToast())
    back()
    compose.waitUntil(WAIT_MS) { !showsForm() }
  }

  @Test
  fun onboardingExplainsAllThreeStepsAndOffersConnect() {
    show()
    assertTrue(shows("Connect a computer"))
    assertTrue(shows("1. Turn on Network access"))
    assertTrue(shows("Settings → Sharing & access", substring = true))
    assertTrue(shows("2. Create a pairing link"))
    assertTrue(shows("Authorized clients → Create link", substring = true))
    assertTrue(shows("3. Connect this phone"))
    assertFalse(shows("Enter pairing link"))
    assertTrue(showsForm())
    assertFalse(shows("t3 up --lan"))
    compose.onNode(hasText("Pair from a terminal")).performScrollTo().performClick()
    assertTrue(shows("t3 up --lan"))
    assertTrue(shows("t3 pair"))
    assertTrue(shows("t3 pair --tailscale", substring = true))
    assertTrue(shows("Sign in with T3 Connect"))
    assertTrue(exchanges.isEmpty())
  }

  @Test
  fun pairingErrorsKeepComputerNamesAndAddressesVerbatim() {
    val unreachable = "http://host.local:3773 did not answer. Check the address and that this phone can reach it."
    val saved = "This address says it is Studio Host, which is saved at another address. Pair at https://host.local, or forget Studio Host first and pair again here."
    assertEquals(unreachable, PairResult.Failed(PairFailure.Unreachable, unreachable).forPhone().message)
    assertEquals(saved, PairResult.Failed(PairFailure.AlreadySaved, saved).forPhone().message)
    assertEquals("Computers", "Hosts".pairingCopy())
  }

  @Test fun preservesRenewableSessionGuidance() {
    assertEquals("Update your computer to support renewable sessions.", PairResult.Failed(PairFailure.ProtocolMismatch, "Update the host to support renewable sessions").forPhone().message)
  }

  @Test
  fun onlyProtocolMismatchesGetActionableUpgradeGuidance() {
    val malformed = PairResult.Failed(PairFailure.Unreachable, "Not a compatible host").forPhone()
    assertEquals(PairFailure.Unreachable, malformed.reason)
    assertFalse(malformed.message.contains("Update"))
    val failure = PairResult.Failed(PairFailure.ProtocolMismatch, "Host speaks protocol 1").forPhone()
    assertTrue(failure.message.contains("T3 Code 0.1.16+"))
    assertTrue(failure.message.contains("create a new link"))
    assertFalse(failure.message.contains("Host"))
  }

  @Test
  fun aPhoneWithACameraOffersToScanAndAsksForNothingToTypeUnlessToldTo() {
    shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    show()
    compose.waitUntil(WAIT_MS) { shows("Connect a computer") }
    assertTrue(shows("Scan QR code"))
    assertFalse(compose.onAllNodes(hasContentDescription("Address")).fetchSemanticsNodes().isNotEmpty())
    tap("Enter pairing link")
    pasteAndPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
  }

  @Test
  fun aKnownAddressCanBeClearedAndWrittenAgain() {
    pairNow()
    shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    compose.runOnIdle { pairings.begin(AWAY) }
    compose.setContent { FastThemeProvider { PairScreen(pairings, core.environments.value, { null }, onBack = null) } }
    compose.onNode(hasContentDescription("Address")).assertTextEquals(AWAY)
    compose.onNode(hasContentDescription("Address")).performTextClearance()
    compose.onNode(hasContentDescription("Address")).performTextInput(FakeWorld.ORIGIN)
    compose.onNode(hasContentDescription("Address")).assertTextEquals(FakeWorld.ORIGIN)
  }

  @Test
  fun aScannedCodeAsksOnlyWhetherToPairAndCanStillBeEdited() {
    shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    show()
    compose.runOnIdle { pairings.offer(world.pairingLink, Pairings.Source.Scan) }
    compose.waitUntil(WAIT_MS) { shows("The code goes to ${FakeWorld.ORIGIN}") }
    assertFalse(compose.onAllNodes(hasContentDescription("Address")).fetchSemanticsNodes().isNotEmpty())
    tap("Edit")
    compose.onNode(hasContentDescription("Address")).assertTextEquals(FakeWorld.ORIGIN)
    pressPair()
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
  }

  @Test
  fun replacingAScannedLinkBindsItsCodeToThePastedOriginForBothSubmitActions() {
    show()
    compose.runOnIdle { pairings.offer(world.pairingLink, Pairings.Source.Scan) }
    tap("Edit")
    val address = compose.onNode(hasContentDescription("Address"))
    val code = compose.onNode(hasContentDescription("Code"))
    address.performTextClearance()
    address.performTextInput(awayWorld.pairingLink.replace(FakeWorld.CODE, "replacement-code"))
    address.assertTextEquals(AWAY)
    code.assertTextEquals("•".repeat("replacement-code".length))
    compose.runOnIdle { assertEquals("replacement-code", pairings.code.text.toString()) }
    address.performTextClearance()
    address.performTextInput(FakeWorld.ORIGIN)
    pressPair()
    assertTrue(shows("Confirm and pair"))
    assertTrue(exchanges.isEmpty())
    tap("Edit")
    code.performImeAction()
    assertTrue(shows("Confirm and pair"))
    assertTrue(exchanges.isEmpty())
    tap("Confirm and pair")
    compose.waitUntil(WAIT_MS) { exchanges.isNotEmpty() }
    assertEquals(listOf("${FakeWorld.ORIGIN}/oauth/token"), exchanges)
  }

  @Test
  fun editingAnUnreachableQrRequiresConfirmationOfTheExactDestination() {
    exchange = { throw dev.deepu.fast.core.net.TransportUnreachable("offline") }
    show()
    compose.runOnIdle { pairings.offer(world.pairingLink, Pairings.Source.Scan) }
    pressPair()
    compose.waitUntil(WAIT_MS) { shows("same Wi-Fi", substring = true) }
    tap("Edit")
    exchange = null
    compose.onNode(hasContentDescription("Address")).performTextClearance()
    compose.onNode(hasContentDescription("Address")).performTextInput(AWAY)
    pressPair()
    compose.waitUntil(WAIT_MS) { shows("Confirm and pair") }
    assertEquals(listOf("${FakeWorld.ORIGIN}/oauth/token"), exchanges)
    tap("Edit")
    pressPair()
    tap("Confirm and pair")
    compose.waitUntil(WAIT_MS) { core.environments.value.isNotEmpty() }
    assertEquals(listOf("${FakeWorld.ORIGIN}/oauth/token", "$AWAY/oauth/token"), exchanges)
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

  @Test
  fun cameraAccessTakenAwayWhileScanningLeavesTheSameWaysOn() {
    shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    val app = shadowOf(compose.activity.application)
    app.grantPermissions(Manifest.permission.CAMERA)
    show()
    tap("Scan QR code")
    compose.waitUntil(WAIT_MS) { shows("The camera could not start") }
    compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
    app.denyPermissions(Manifest.permission.CAMERA)
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    compose.waitUntil(WAIT_MS) { shows("The camera is off for this app") }
    assertTrue(shows("Allow camera"))
    tap("Type it instead")
    compose.waitUntil(WAIT_MS) { showsForm() }
  }

  @Composable
  private fun Root() = FastThemeProvider { FastAppRoot(core, pairings, Shares(core, { null }, scope), mutableIntStateOf(0), launches, automation = false) }

  private fun show() {
    core
    compose.setContent { Root() }
    compose.waitForIdle()
  }

  private fun pasteAndPair(to: FakeWorld = world) {
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasContentDescription("Address")).fetchSemanticsNodes().size == 1 }
    compose.onNode(hasContentDescription("Address")).performScrollTo().performTextInput(to.pairingLink)
    compose.onNode(hasContentDescription("Address")).assertTextEquals(to.origin)
    compose.onNode(hasContentDescription("Code")).assertTextEquals("•".repeat(FakeWorld.CODE.length))
    compose.runOnIdle { assertEquals(FakeWorld.CODE, pairings.code.text.toString()) }
    pressPair()
  }

  private fun pressPair() = compose.onNode(hasText("Pair")).performScrollTo().performClick()

  private fun tap(text: String) = compose.onNode(hasText(text) and hasClickAction()).performClick()

  private fun back() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }

  private fun showsForm() = compose.onAllNodes(hasContentDescription("Address")).fetchSemanticsNodes().isNotEmpty() || shows("Pair with this computer?")

  private fun shows(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring)).fetchSemanticsNodes().isNotEmpty()

  private fun pairNow() {
    runBlocking { withTimeout(WAIT_MS) { check(core.pair(world.pairingLink) is PairResult.Paired) } }
    exchanges.clear()
  }

  private fun hostOf(url: String) = if (AWAY.substringAfter("://") in url) awayHost else host

  private fun readyCore(): T3Core {
    val dir = File(compose.activity.filesDir, "pairing").apply { deleteRecursively() }
    val http = HttpTransport { request ->
      if (request.url.endsWith("/oauth/token")) {
        exchanges += request.url
        exchange?.invoke()
      }
      hostOf(request.url).execute(request)
    }
    val sockets = WireSocketFactory { url, headers, listener -> hostOf(url).open(url, headers, listener) }
    val real = T3Core(corePlatform(dir, InMemoryVault(), sockets, http, scope, { "test" }))
    real.startInFront()
    return object : T3Core by real {
      override fun thread(ref: ThreadRef) = real.thread(ref).also { opened += ref }
    }
  }

  private companion object {
    val THREAD = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId("thread-3"))
    val AWAY_THREAD = ThreadRef(EnvironmentId("env-away"), ThreadId("thread-3"))
    const val AWAY = "http://away.t3.local"
    const val WAIT_MS = 15_000L
  }
}
