package dev.deepu.fast.app.cloud

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import dev.deepu.fast.core.cloud.CloudDial
import dev.deepu.fast.core.cloud.ConnectPlan
import dev.deepu.fast.core.cloud.ConnectRoute
import dev.deepu.fast.core.cloud.Membership
import dev.deepu.fast.core.cloud.Provenance
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.persist.CredentialRef
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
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
  private val engine = CloudAccountEngine(display, vault, SealedProofKeys(vault), System::currentTimeMillis, { UUID.randomUUID().toString() }, "test")
  private val direct = ConnectRoute(EnvironmentId("desk"), Origin("http", "10.0.0.1", 3000), Provenance.Direct, credential = CredentialRef("lan"))
  private val saved = mutableListOf(direct)
  private var cleanup: ConnectPlan? = null
  private val connected = mutableListOf<CloudDial.Connected>()
  private val controller = ConnectController(scope, engine, display, { saved }, { cleanup = it }, { connected.add(it) })

  @After fun close() = scope.cancel()

  private fun show(signedIn: Boolean = false, dark: Boolean = false) {
    if (signedIn) {
      http.restored = true
      runBlocking { vault.write(CredentialRef("connect.clerk"), "native") }
    }
    compose.setContent { FastThemeProvider(dark) { ConnectScreen(controller) {} } }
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
    input.performImeAction()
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
    await("New code sent to alex@example.org")
    assertEquals(2, http.calls.count { it.body == "strategy=email_code&email_address_id=e" })
    submit("Email code", "000000")
    await("Incorrect code. Try again.")
    submit("Email code", "001234")
    await("Desktop")
    compose.onNodeWithText("alex@example.org").assertIsDisplayed()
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
    http.discoveryFails = true
    compose.onNodeWithContentDescription("Refresh").performClick()
    await("T3 Connect couldn’t complete the request. Try again.")
    tap("Connect")
    await("Revoked")
    assertTrue(connected.isEmpty())
    compose.onNodeWithText("Also paired directly").assertIsDisplayed()
  }

  @Test fun approvalBindsDisplayedKeyAndRefreshesDiscovery() {
    http.hostRequest = true
    show(signedIn = true, dark = true)
    await("EPYM-174E")
    compose.onNodeWithText("Linux").assertIsDisplayed()
    tap("Approve")
    await("Desktop")
    assertEquals("""{"hostKeyThumbprint":"$fingerprint"}""", http.calls.single { it.url.endsWith("/approve") }.body)
    assertEquals(2, http.calls.count { it.url.endsWith("/environments") })
    compose.onNodeWithText("EPYM-174E").assertDoesNotExist()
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
    await("alex@example.org")
    tap("Connect")
    await("Connected")
    assertTrue(engine.isCurrent(connected.single()))
  }
}
