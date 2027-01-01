package dev.deepu.fast.app.access

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.access.AccessAdminStore
import dev.deepu.fast.core.access.AccessHost
import dev.deepu.fast.core.access.AccessRpc
import dev.deepu.fast.core.access.ServerRegistration
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.cloud.Membership
import dev.deepu.fast.core.net.HttpResponse
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

private const val START = "2026-12-14T10:00:00.000Z"
private const val END = "2031-12-15T10:00:00.000Z"
private const val SCOPES = """["orchestration:read","orchestration:operate","access:read","access:write","filesystem:read"]"""
private const val CLIENT = """{"sessionId":"web","subject":"browser","scopes":$SCOPES,"client":{"label":"Work laptop","deviceType":"desktop","os":"Linux","browser":"Firefox"},"method":"browser-session-cookie","issuedAt":"$START","expiresAt":"$END","lastConnectedAt":null,"connected":true,"current":false}"""
private const val LINK = """{"id":"l1","subject":"browser","scopes":["orchestration:read"],"label":"Kitchen tablet","createdAt":"$START","expiresAt":"$END"}"""

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessAdminScreenTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val scope = MainScope()
  private val desk = EnvironmentId("desk")
  private val thread = ThreadRef(desk, ThreadId("conversation"))
  private var copied = ""
  private var shared = ""
  private var denied = false
  private var guest = 1
  private var connectAllowed = true
  private val requests = mutableListOf<String>()
  private val relay = ServerRegistration(desk, Membership("account", 1)) { _, _ ->
    requests += "verify"
    true
  }
  private val rpc = object : AccessRpc {
    override fun events() = flow {
      emit("""{"version":1,"revision":1,"type":"snapshot","payload":{"clientSessions":[$CLIENT],"pairingLinks":[$LINK]}}""")
      awaitCancellation()
    }

    override suspend fun call(method: String, payload: String): String {
      requests += payload
      return when (method) {
        "server.getConfig" -> """{"settings":{"guestSharingEnabled":true},"managedPolicy":{"limits":{"connect":$connectAllowed}}}"""
        "orchestration.getThreadProjection" -> {
          val share = if (guest == 0) "null" else
            """{"id":"g$guest","host":"desk.test","createdAt":"$START","expiresAt":"$END","guestName":"Sam","messages":[]}"""
          """{"thread":{"id":"conversation","title":"Release plan","guestShare":$share}}"""
        }
        "guestShare.create" -> {
          guest++
          """{"url":"https://desk.test/guest#test$guest","share":{"id":"g$guest","host":"desk.test","createdAt":"$START","expiresAt":"$END","guestName":null,"messages":[]}}"""
        }
        "orchestration.dispatchCommand" -> {
          guest = 0
          """{"sequence":5}"""
        }
        else -> error(method)
      }
    }
  }
  private val host = AccessHost(desk, "Studio Mac", Origin("https", "desk.test", null), {
    it.body?.let(requests::add)
    when {
      it.url.endsWith("/api/orchestration/shell?compactShell=1&compactIds=1") -> HttpResponse(200, """{"compactShell":true,"snapshotSequence":7,"threads":[{"id":"conversation","projectId":"p","title":"Release plan","createdAt":"$START","updatedAt":"$END"}]}""")
      it.method == "GET" -> HttpResponse(200, """{"authenticated":true,"scopes":$SCOPES,"permissions":${if (denied) "[]" else SCOPES}}""")
      it.url.endsWith("pairing-token") -> HttpResponse(200, """{"id":"new","credential":"EXAMPLE23456","expiresAt":"$END"}""")
      else -> HttpResponse(200, """{"revoked":true}""")
    }
  }, rpc, relay)
  private val store = AccessAdminStore(scope, { listOf(host) })

  @After fun close() = scope.cancel()

  private fun show(dark: Boolean = false, standalone: Boolean = false) {
    compose.setContent {
      FastThemeProvider(dark) {
        val colors = Fast.colors
        contrast(colors.foreground, colors.groupedCard)
        contrast(colors.foregroundMuted, colors.groupedCard)
        contrast(colors.foregroundMuted, colors.screen)
        contrast(colors.primaryForeground, colors.primary)
        contrast(colors.dangerForeground, colors.danger)
        contrast(colors.secondaryForeground, colors.secondary)
        if (standalone) GuestShareSheet(store, thread, "Release plan", { copied = it }, { shared = it }) {}
        else AccessAdminScreen(store, { copied = it }, { shared = it }) {}
      }
    }
    compose.waitForIdle()
  }

  private fun contrast(a: Color, b: Color) {
    val ratio = (maxOf(a.luminance(), b.luminance()) + 0.05) / (minOf(a.luminance(), b.luminance()) + 0.05)
    assertTrue(ratio >= 4.5, "Contrast $ratio")
  }

  private fun open(label: String) {
    compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
    compose.onNodeWithText(label).assertIsDisplayed().performClick()
  }

  private fun tap(label: String) {
    compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
  }

  private fun shot(name: String, sheet: Boolean = false) {
    val folder = System.getenv("ACCESS_SHOTS") ?: return
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(bitmap)
      window.draw(canvas)
      if (sheet) ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
      File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
  }

  @Test fun permissionsSessionAndRevocations() {
    show()
    open("Manage access")
    compose.onNodeWithText("access:write").performScrollTo().assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    open("Work laptop")
    tap("Revoke access")
    tap("Cancel")
    assertTrue(requests.none { "sessionId" in it })
    tap("Revoke access")
    tap("Confirm revoke access")
    compose.onNodeWithText("Session ended").assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    assertTrue("""{"sessionId":"web"}""" in requests)
    open("Kitchen tablet")
    tap("Revoke link")
    tap("Confirm revoke link")
    compose.onNodeWithContentDescription("Close").performClick()
    assertTrue("""{"id":"l1"}""" in requests)
    open("Release plan")
    tap("Stop sharing")
    tap("Confirm stop sharing")
    compose.onNodeWithContentDescription("Close").performClick()
    assertTrue(requests.any { "thread.guest-share.close" in it && "shareId" !in it })
    open("Server registration")
    compose.onNodeWithText("To disconnect this server from T3 Connect, unlink it on Studio Mac.").assertIsDisplayed()
    compose.onNodeWithText("Confirm deregister server").assertDoesNotExist()
    assertEquals("verify", requests.last())
  }

  @Test fun lightReadOnly() = pairing(false)
  @Test fun darkCustom() = pairing(true)

  private fun pairing(dark: Boolean) {
    show(dark)
    val mode = if (dark) "dark" else "light"
    shot("access-$mode")
    open("Create pairing link")
    shot("pairing-$mode", true)
    tap("Full")
    if (dark) {
      tap("Custom")
      compose.onNodeWithContentDescription("Run agents and manage threads").performScrollTo().performClick()
    } else tap("Read-only")
    tap("Create link")
    tap("Copy code")
    tap("Share link")
    assertEquals("EXAMPLE23456", copied)
    assertEquals("https://desk.test/pair#token=EXAMPLE23456", shared)
    assertEquals(dark, "orchestration:operate" in requests.last())
    assertTrue("access:write" !in requests.last())
    compose.onNodeWithContentDescription("Close").performClick()
    open("Create pairing link")
    tap("Full")
    tap("Create link")
    compose.waitForIdle()
    assertTrue("access:write" in requests.last())
    tap("Revoke link")
    tap("Confirm revoke link")
    compose.waitForIdle()
    assertEquals("""{"id":"new"}""", requests.last())
  }

  @Test fun blockedConnectAllowsStoppingButNotCreatingOrReplacing() {
    connectAllowed = false
    show(standalone = true)
    compose.onNodeWithText("Replace link").assertDoesNotExist()
    tap("Stop sharing")
    tap("Confirm stop sharing")
    compose.onNodeWithText("Guest links require Labs and T3 Connect.").assertIsDisplayed()
    compose.onNodeWithText("Create guest link").assertDoesNotExist()
  }

  @Test fun createReplaceShareAndStopGuest() {
    guest = 0
    show(dark = true, standalone = true)
    tap("Create guest link")
    tap("Copy guest link")
    assertEquals("https://desk.test/guest#test1", copied)
    shot("guest-dark", true)
    tap("Replace link")
    tap("Confirm replace link")
    tap("Share guest link")
    assertEquals("https://desk.test/guest#test2", shared)
    tap("Stop sharing")
    tap("Confirm stop sharing")
    compose.onNodeWithText("Create guest link").assertIsDisplayed()
    assertTrue(requests.any { "thread.guest-share.close" in it && "shareId" !in it })
  }

  @Test @Config(qualifiers = "w320dp-h600dp-xhdpi")
  fun restrictedClientCanInspectButCannotMint() {
    denied = true
    show()
    compose.onNodeWithText("Create pairing link").assertDoesNotExist()
    open("Limited access")
    compose.onNodeWithText("No permissions granted.").assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    denied = false
    compose.onNodeWithContentDescription("Refresh").performClick()
    open("Create pairing link")
    tap("Read-only")
    tap("Create link")
    tap("Copy code")
    assertEquals("EXAMPLE23456", copied)
  }
}
