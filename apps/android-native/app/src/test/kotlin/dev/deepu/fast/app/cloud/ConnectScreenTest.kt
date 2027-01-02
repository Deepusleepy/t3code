package dev.deepu.fast.app.cloud

import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.graphics.createBitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.deepu.fast.app.ui.FastSheetHost
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.cloud.CloudAccount
import dev.deepu.fast.core.cloud.CLERK_ORIGIN
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.CloudFailure
import dev.deepu.fast.core.cloud.CloudResponse
import dev.deepu.fast.core.cloud.ConnectPlan
import dev.deepu.fast.core.cloud.ConnectPlanner
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.Membership
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.persist.CredentialRef
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectScreenTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val scope = MainScope()
  private val http = FakeCloudTransport()
  private val vault = InMemoryVault()
  private val display = ConnectDisplayHttp(http)
  private fun newEngine() = CloudAccountEngine(display, vault, SealedProofKeys(vault), { http.now }, { UUID.randomUUID().toString() }, "test")
  private val engine = newEngine()
  private val direct = ConnectRoute(EnvironmentId("desk"), Origin("http", "10.0.0.1", 3000), Provenance.Direct, credential = CredentialRef("lan"))
  private val saved = mutableListOf(direct)
  private var cleanup: ConnectPlan? = null
  private val connected = mutableListOf<CloudDial.Connected>()
  private var routeCallback: suspend (CloudDial.Connected) -> Unit = { connected.add(it) }
  private val controller = ConnectController(scope, engine, display, { saved }, {
    assertEquals(null, engine.account)
    cleanup = ConnectPlanner.signOut(saved)
  }, { dial ->
    routeCallback(dial)
    if (engine.isCurrent(dial)) {
      saved.removeAll { it.source == Provenance.ManagedTunnel }
      saved.add(engine.plan(saved).routes.getValue(direct.id).single { it.source == Provenance.ManagedTunnel })
    }
  }, { http.now })
  private val unlinked = refused("environment_link_not_found")
  private val provisioning = refused("managed_endpoint_allocation_not_ready")

  private fun refused(reason: String) = CloudResponse(HttpResponse(403,
    """{"code":"environment_connect_not_authorized","reason":"$reason"}"""))

  private fun awaitMain(condition: () -> Boolean) {
    compose.waitUntil(15000) { compose.runOnIdle(condition) }
  }

  private fun settle() {
    awaitMain { scope.coroutineContext.job.children.none() }
    compose.waitForIdle()
  }

  private fun refresh() {
    compose.onNodeWithContentDescription("Refresh").performClick()
    settle()
  }

  @After fun close() = scope.cancel()

  private fun show(signedIn: Boolean = false, dark: Boolean = false, close: () -> Unit = {}) {
    if (signedIn) {
      http.restored = true
      runBlocking { vault.write(CredentialRef("connect.clerk"), "native") }
    }
    compose.setContent { FastThemeProvider(dark) { ConnectScreen(controller, close) } }
    await(if (signedIn && !http.restoreFails) "Desktop" else if (http.restoreFails) "Try again" else "Sign in")
  }

  private fun await(label: String) {
    compose.waitUntil(15000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() && !controller.busy }
    compose.waitForIdle()
  }

  private fun tap(label: String) {
    compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
  }

  private fun submit(field: String, value: String) {
    val input = compose.onNodeWithContentDescription(field)
    input.performTextReplacement(value)
    val secret = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    if (field == "Password" || field == "Backup code") input.assert(secret)
    else input.assert(!secret).assertTextEquals(value)
    input.performImeAction()
  }

  @Test fun autofillingAnEmailLeavesTheFieldBackgroundUnchanged() {
    compose.setContent { FastThemeProvider(dark = true) { FastSheetHost { ConnectScreen(controller) {} } } }
    await("Sign in")
    tap("Sign in")
    val field = compose.onNodeWithContentDescription("Email address")
    val view = compose.activity.findViewById<View>(android.R.id.content)
    fun background(): Int {
      val bounds = field.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
      return compose.runOnIdle {
        val image = createBitmap(view.width, view.height)
        view.draw(Canvas(image))
        val color = image.getPixel((bounds.right - bounds.width / 4).toInt(), bounds.center.y.toInt())
        image.recycle()
        color
      }
    }
    val before = background()
    val address = "a@example.org"
    field.performSemanticsAction(SemanticsActions.OnFillData) { assertTrue(it(assertNotNull(FillableData.createFromText(address)))) }
    field.assertTextEquals(address)
    assertEquals(before, background())
    field.performImeAction()
    await("Send email code")
    assertEquals(address, engine.pendingSignIn?.email)
  }

  @Test fun changeEmailReplacesTheChallengeAndKeepsActionsAboveTheKeyboard() {
    compose.setContent { FastThemeProvider { FastSheetHost { ConnectScreen(controller) {} } } }
    await("Sign in")
    tap("Sign in")
    val view = compose.activity.findViewById<View>(android.R.id.content)
    val keyboard = (500 * compose.density.density).toInt()
    compose.runOnIdle {
      val ime = WindowInsetsCompat.Type.ime()
      val insets = WindowInsetsCompat.Builder().setInsets(ime, Insets.of(0, 0, 0, keyboard)).setVisible(ime, true).build()
      ViewCompat.dispatchApplyWindowInsets(view, insets)
    }
    fun aboveKeyboard(label: String) {
      val action = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
      assertTrue(action.boundsInWindow.bottom <= view.height - keyboard + 1)
    }
    submit("Email address", "bad")
    aboveKeyboard("Enter a valid email address.")
    aboveKeyboard("Continue")
    submit("Email address", "alex@example.org")
    await("Send email code")
    tap("Send email code")
    await("Email code")
    submit("Email code", "000000")
    await("Incorrect code. Try again.")
    aboveKeyboard("Incorrect code. Try again.")
    aboveKeyboard("Verify")
    tap("Change email")
    compose.onNodeWithContentDescription("Email address").assertIsFocused().assertTextEquals("")
    compose.onNodeWithText("Incorrect code. Try again.").assertDoesNotExist()
    compose.onNodeWithText("Email code").assertDoesNotExist()
    await("Continue")
    assertEquals(null, engine.pendingSignIn)
    assertEquals(null, runBlocking { vault.read(CredentialRef("connect.clerk.pending")) })
    submit("Email address", "other@example.org")
    await("Send email code")
    assertEquals("other@example.org", engine.pendingSignIn?.email)
  }

  @Test fun nestedClientSuppliesThePrimaryEmail() {
    val user = """{"id":"user","primary_email_address_id":"e","email_addresses":[{"id":"e","email_address":"alex@example.org"}]}"""
    val body = """{"response":{"client":{"sessions":[{"id":"sid","status":"active","user":$user}]}}}"""
    val nested = ConnectDisplayHttp { CloudResponse(HttpResponse(200, body)) }
    runBlocking { nested.execute(HttpRequest("GET", "$CLERK_ORIGIN/v1/client")) }
    assertEquals("alex@example.org", nested.email(CloudAccount("user", "sid")))
  }

  @Test fun firstComputerCompletesOnceOnlyAfterApprovalAndAttachment() {
    saved.clear()
    http.pending = true
    var completed = 0
    show(signedIn = true, dark = true) { completed++ }
    await("Online")
    tap("Connect")
    await("Pending device approval")
    assertEquals(0, completed)
    http.pending = false
    tap("Check approval")
    awaitMain { completed == 1 }
    assertEquals(Provenance.ManagedTunnel, saved.single().source)
    refresh()
    assertEquals(1, completed)
  }

  @Test fun forgettingTheAttachedRouteAllowsConnectingAgain() {
    show(signedIn = true)
    await("Online")
    tap("Connect")
    await("Connected")
    compose.runOnIdle {
      saved.clear()
      controller.restore()
    }
    compose.onNodeWithText("Connected").assertDoesNotExist()
    compose.onNodeWithText("Also paired directly").assertDoesNotExist()
    tap("Connect")
    await("Connected")
  }

  @Test fun sessionLossReturnsToSignInAndKeepsDirectRoutes() {
    show(signedIn = true)
    await("Online")
    compose.runOnIdle { engine.invalidateAccess() }
    await("Sign in")
    settle()
    assertEquals(null, controller.signedInAs)
    assertEquals(null, controller.machines)
    assertEquals(listOf(direct), cleanup?.routes?.get(direct.id))
    tap("Sign in")
    compose.onNodeWithContentDescription("Email address").assertIsDisplayed()
  }

  @Test fun resetDrainsDiscoveryAndClearsAccountAndDisplay() {
    show(signedIn = true)
    await("Online")
    val started = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/environments")) {
        started.complete(Unit)
        awaitCancellation()
      }
      null
    }
    compose.onNodeWithContentDescription("Refresh").performClick()
    awaitMain { started.isCompleted }
    val closing = MainScope().async { controller.close() }
    awaitMain { closing.isCompleted }
    runBlocking { closing.await() }
    assertEquals(null, engine.account)
    assertEquals(null, controller.signedInAs)
    assertEquals(null, controller.machines)
    assertEquals(null, controller.requests)
    assertTrue(display.published.isEmpty())
    assertTrue(!controller.restored)
  }

  @Test fun recreatedClientResumesTheVisibleCodeFieldWithoutSendingAnotherCode() {
    runBlocking(Dispatchers.IO) {
      val prior = newEngine()
      prior.begin("alex@example.org")
      prior.prepareEmail()
    }
    compose.setContent { FastThemeProvider(false) { ConnectScreen(controller) {} } }
    await("Email code")
    assertEquals("alex@example.org", controller.login?.email)
    assertEquals(1, http.calls.count { "prepare_first" in it.url })
    assertEquals(0, compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE)
    submit("Email code", "001234")
    await("Desktop")
  }

  @Test fun signedOutRestoreIsLocalAndResendRequiresATap() {
    show()
    assertTrue(http.calls.isEmpty())
    tap("Sign in")
    submit("Email address", "invalid")
    await("Enter a valid email address.")
    assertTrue(http.calls.isEmpty())
    submit("Email address", "alex@example.org")
    await("Send email code")
    assertEquals(0, http.calls.count { "prepare_first" in it.url })
    tap("Send email code")
    await("Email code")
    submit("Email code", "123")
    await("Enter the six-digit code.")
    tap("Resend code")
    await("New code sent to a***@example.org")
    assertEquals(2, http.calls.count { it.body == "strategy=email_code&email_address_id=e" })
    submit("Email code", "000000")
    await("Incorrect code. Try again.")
    submit("Email code", "001234")
    await("Desktop")
    compose.onNodeWithText("a***@example.org").assertIsDisplayed()
    compose.onNodeWithText("alex@example.org", substring = true).assertDoesNotExist()
    compose.onNodeWithContentDescription("Show email").assertDoesNotExist()
  }

  @Test fun passwordThenAuthenticator() = passwordChallenge(backup = false)

  @Test fun passwordThenBackupCode() = passwordChallenge(backup = true)

  private fun passwordChallenge(backup: Boolean) {
    http.password = true
    show(dark = true)
    tap("Sign in")
    submit("Email address", "alex@example.org")
    await("Password")
    submit("Password", "pass")
    await("Authenticator code")
    if (backup) {
      tap("Use backup code")
      submit("Backup code", "abc-123")
    } else submit("Authenticator code", "987654")
    await("Desktop")
    assertTrue(http.calls.none { "prepare_" in it.url })
  }

  @Test fun pendingGrantCanBeCheckedWithoutDuplicatingTheMachineOrDroppingDirectAccess() {
    http.pending = true
    show(signedIn = true)
    await("Online")
    compose.onAllNodesWithText("Desktop").assertCountEquals(1)
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
    compose.onNodeWithText("Publish-only").assertExists()
    compose.onAllNodesWithText("Connect").assertCountEquals(1)
    tap("Connect")
    await("Pending device approval")
    val pending = assertIs<CloudDial.Pending>(controller.machines!!.first().dial)
    compose.onNodeWithText(pending.verificationCode).assertIsDisplayed()
    compose.onNodeWithText("Expires in", substring = true).assertIsDisplayed()
    assertTrue(connected.isEmpty())
    http.pending = false
    tap("Check approval")
    await("Connected")
    assertTrue(engine.isCurrent(connected.single()))
    assertEquals(1, http.calls.count { it.url.endsWith("/connect") })
    assertTrue(http.calls.none { "/publish/" in it.url })
    saved += direct.copy(source = Provenance.PairedOverConnect, membership = Membership("user", 1), credential = CredentialRef("derived"))
    tap("Sign out")
    await("Sign in")
    val plan = assertNotNull(cleanup)
    assertEquals(listOf(direct), plan.routes[direct.id])
    assertEquals(setOf(CredentialRef("derived")), plan.deleteCredentials)
    assertTrue(plan.hidden.isEmpty())
    assertTrue(!engine.isCurrent(connected.single()))
  }

  @Test fun failedRefreshKeepsOfflineComputerAndRefusalNeverPublishesAccess() {
    http.online = false
    http.revoked = true
    show(signedIn = true, dark = true)
    await("Offline")
    val requestsBefore = http.calls.count { it.url.endsWith("/host-requests") }
    http.discoveryFails = true
    compose.onNodeWithContentDescription("Refresh").performClick()
    await("T3 Connect couldn’t complete the request. Try again.")
    assertEquals(requestsBefore, http.calls.count { it.url.endsWith("/host-requests") })
    tap("Reconnect")
    await("Revoked")
    assertTrue(connected.isEmpty())
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
  }

  @Test fun approvalBindsDisplayedKeyAndRefreshesDiscovery() {
    http.hostRequest = true
    show(signedIn = true, dark = true)
    await("EPYM-174E")
    compose.onNodeWithText("Reported host name: Linux").assertIsDisplayed()
    compose.onNodeWithText("linux").assertDoesNotExist()
    compose.onNodeWithContentDescription("Approve Linux · EPYM-174E").assertIsDisplayed()
    compose.onNodeWithContentDescription("Reject Linux · EPYM-174E").assertIsDisplayed()
    tap("Approve")
    await("Desktop")
    assertEquals("""{"hostKeyThumbprint":"$fingerprint"}""", http.calls.single { it.url.endsWith("/approve") }.body)
    assertEquals(2, http.calls.count { it.url.endsWith("/environments") })
    compose.onNodeWithText("EPYM-174E").assertDoesNotExist()
    compose.onNodeWithText("Approve").assertDoesNotExist()
    compose.onNodeWithText("Approved. Waiting for the computer to finish linking.").assertIsDisplayed()
    http.approved = false
    compose.onNodeWithContentDescription("Refresh").performClick()
    await("Desktop")
    compose.onNodeWithText("Reported host name: Linux").assertDoesNotExist()
  }

  @Test fun rejectionUsesTheDisplayedRequest() {
    http.hostRequest = true
    show(signedIn = true)
    await("EPYM-174E")
    tap("Reject")
    await("Desktop")
    assertTrue(http.calls.any { it.url.endsWith("/hr_aaaaaaaaaaaaaaaa/reject") })
    compose.onNodeWithText("EPYM-174E").assertDoesNotExist()
  }

  @Test fun restoreOutageDoesNotSignOutOrForgetSavedRoutes() {
    http.restoreFails = true
    show(signedIn = true)
    assertEquals(null, cleanup)
    http.restoreFails = false
    tap("Try again")
    await("a***@example.org")
    tap("Connect")
    await("Connected")
    assertTrue(engine.isCurrent(connected.single()))
  }

  @Test fun cancellingChallengeLeavesNextLaunchLocal() {
    show()
    tap("Sign in")
    submit("Email address", "alex@example.org")
    await("Send email code")
    compose.onNodeWithContentDescription("Close").performClick()
    settle()
    val before = http.calls.size
    assertEquals(null, runBlocking(Dispatchers.IO) { newEngine().restore() })
    assertEquals(before, http.calls.size)
    assertEquals(null, cleanup)
  }

  @Test fun oldStatusCannotReplaceFreshPendingCode() {
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/status")) {
        started.complete(Unit)
        resume.await()
        unlinked
      } else null
    }
    http.pending = true
    show(signedIn = true)
    awaitMain { started.isCompleted }
    tap("Connect")
    await("Pending device approval")
    val code = assertIs<CloudDial.Pending>(controller.machines!!.first().dial).verificationCode
    resume.complete(Unit)
    settle()
    compose.onNodeWithText(code).assertIsDisplayed()
    compose.onNodeWithText("Check approval").assertIsDisplayed()
    compose.onNodeWithText("Revoked").assertDoesNotExist()
  }

  @Test fun checkingApprovalHonorsAnUnlinkFromTheSameGrant() {
    http.pending = true
    show(signedIn = true)
    tap("Connect")
    await("Check approval")
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/status")) {
        started.complete(Unit)
        resume.await()
        unlinked
      } else null
    }
    http.pending = false
    compose.onNodeWithContentDescription("Refresh").performClick()
    awaitMain { started.isCompleted && !controller.busy }
    tap("Check approval")
    compose.waitForIdle()
    resume.complete(Unit)
    settle()
    compose.onNodeWithText("Revoked").assertIsDisplayed()
    assertEquals(1, http.calls.count { it.url.endsWith("/oauth/token") })
    assertTrue(connected.isEmpty())
  }

  @Test fun unlinkDuringRoutePublicationInvalidatesReusedGrant() {
    invalidateDuringPublication(unlinked)
    compose.onNodeWithText("Revoked").assertIsDisplayed()
    compose.onNodeWithText("Connect").assertDoesNotExist()
  }

  @Test fun provisioningDuringRoutePublicationAllowsRetry() {
    invalidateDuringPublication(provisioning)
    compose.onNodeWithText("Unavailable").assertIsDisplayed()
    compose.onNodeWithText("Revoked").assertDoesNotExist()
    http.intercept = { null }
    tap("Connect")
    await("Connected")
    assertTrue(engine.isCurrent(connected.last()))
  }

  @Test fun refusedStatusDuringRoutePublicationKeepsMembershipButBlocksAccess() {
    invalidateDuringPublication(CloudResponse(HttpResponse(403, """{"code":"auth_invalid"}""")))
    assertTrue(direct.id in engine.plan(emptyList()).routes)
    compose.onNodeWithText("Revoked").assertIsDisplayed()
    compose.onNodeWithText("Connect").assertDoesNotExist()
  }

  private fun invalidateDuringPublication(failure: CloudResponse) {
    http.pending = true
    show(signedIn = true)
    await("Online")
    tap("Connect")
    await("Pending device approval")
    val started = CompletableDeferred<Unit>()
    val resumeStatus = CompletableDeferred<Unit>()
    val resumeCallback = CompletableDeferred<Unit>()
    http.intercept = { url ->
      if (url.endsWith("/status")) {
        started.complete(Unit)
        resumeStatus.await()
        failure
      } else null
    }
    val status = scope.async(Dispatchers.IO) {
      assertFailsWith<CloudFailure> { engine.status(direct.id) }
    }
    awaitMain { started.isCompleted }
    routeCallback = {
      connected.add(it)
      resumeCallback.await()
    }
    http.pending = false
    tap("Check approval")
    awaitMain { connected.isNotEmpty() }
    resumeStatus.complete(Unit)
    runBlocking { status.await() }
    assertTrue(!engine.isCurrent(connected.single()))
    resumeCallback.complete(Unit)
    settle()
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
    compose.onNodeWithText("Connected").assertDoesNotExist()
    compose.onNodeWithText("Check approval").assertDoesNotExist()
  }

  @Test fun offlineRefreshAllowsFreshDialInsteadOfReusingCachedAccess() {
    show(signedIn = true)
    await("Online")
    tap("Connect")
    await("Connected")
    http.online = false
    refresh()
    compose.onNodeWithText("Offline").assertIsDisplayed()
    http.online = true
    tap("Reconnect")
    await("Connected")
    assertEquals(2, http.calls.count { it.url.endsWith("/connect") })
  }

  @Test fun provisioningFailureIsRetryableWhileUnlinkIsRevoked() {
    http.intercept = { if (it.endsWith("/status") || it.endsWith("/connect")) provisioning else null }
    show(signedIn = true)
    settle()
    compose.onNodeWithText("Unavailable").assertIsDisplayed()
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
    tap("Connect")
    settle()
    compose.onNodeWithText("Unavailable").assertIsDisplayed()
    compose.onNodeWithText("Access denied", substring = true).assertDoesNotExist()
    http.intercept = { if (it.endsWith("/status")) unlinked else null }
    refresh()
    compose.onNodeWithText("Revoked").assertIsDisplayed()
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
    compose.onNodeWithText("Connect").assertDoesNotExist()
  }

  @Test fun deniedPendingExchangeRemovesVerificationCode() {
    http.pending = true
    show(signedIn = true)
    tap("Connect")
    await("Pending device approval")
    val code = assertIs<CloudDial.Pending>(controller.machines!!.first().dial).verificationCode
    http.intercept = { if (it.endsWith("/oauth/token")) CloudResponse(HttpResponse(401, "{}")) else null }
    tap("Check approval")
    settle()
    compose.onNodeWithText("Revoked").assertIsDisplayed()
    compose.onNodeWithText(code).assertDoesNotExist()
    assertTrue(connected.isEmpty())
  }

  @Test fun expiredAccessCanReconnectAfterRefresh() = reconnectAfterExpiry(discoveryFails = false)

  @Test fun expiredAccessCanReconnectWhenDiscoveryFails() = reconnectAfterExpiry(discoveryFails = true)

  private fun reconnectAfterExpiry(discoveryFails: Boolean) {
    show(signedIn = true)
    tap("Connect")
    await("Connected")
    http.now = connected.single().credential.expiresAtEpochMs
    http.discoveryFails = discoveryFails
    refresh()
    if (discoveryFails) compose.onNodeWithText("T3 Connect couldn’t complete the request. Try again.").assertIsDisplayed()
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
    compose.onNodeWithText("Session expired").assertIsDisplayed()
    compose.onNodeWithText("Connected").assertDoesNotExist()
    tap("Reconnect")
    await("Connected")
    assertEquals(2, connected.size)
  }

  @Test fun expiredCodeRequiresANewGrant() {
    http.pending = true
    show(signedIn = true)
    tap("Connect")
    await("Pending device approval")
    val pending = assertIs<CloudDial.Pending>(controller.machines!!.first().dial)
    http.now = pending.expiresAtMs
    compose.mainClock.advanceTimeBy(1100)
    compose.onNodeWithText("Code expired").assertIsDisplayed()
    compose.onNodeWithText(pending.verificationCode).assertDoesNotExist()
    http.pending = false
    tap("Reconnect")
    await("Connected")
    assertEquals(2, http.calls.count { it.url.endsWith("/connect") })
  }

  @Test fun cancelInterruptsCodeDeliveryBeforeNextSignIn() {
    val started = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    http.intercept = {
      if (it.endsWith("/prepare_first_factor")) {
        started.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          cancelled.complete(Unit)
        }
      }
      null
    }
    show()
    tap("Sign in")
    submit("Email address", "alex@example.org")
    await("Send email code")
    tap("Send email code")
    awaitMain { started.isCompleted }
    compose.onNodeWithContentDescription("Close").performClick()
    settle()
    assertTrue(cancelled.isCompleted)
    tap("Sign in")
    submit("Email address", "alex@example.org")
    await("Send email code")
    assertEquals(2, http.calls.count { it.url.substringBefore('?').endsWith("/client") })
  }

  @Test fun rateLimitExplanationSurvivesChangingEmailAndDismissing() {
    http.intercept = { if (it.endsWith("/prepare_first_factor")) CloudResponse(HttpResponse(429, "{}"), retryAfter = "60") else null }
    show()
    tap("Sign in")
    submit("Email address", "alex@example.org")
    await("Send email code")
    tap("Send email code")
    val warning = "Too many attempts. Wait before trying again."
    await(warning)
    tap("Change email")
    compose.onNodeWithText(warning).assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    await(warning)
    compose.onNodeWithText("Sign in").assertIsNotEnabled()
  }
}
