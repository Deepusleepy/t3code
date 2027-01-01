package dev.deepu.fast.app.admin

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.core.*
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.McpSignIn
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccountSheetsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val dark = mutableStateOf(false)
  private val methods = mutableListOf<String>()
  private var config = """
    {"settings":{"defaultModelSelection":{"instanceId":"claudeAgent","model":"sonnet"}},
     "providers":[
       {"instanceId":"claudeAgent","driver":"claudeAgent","displayName":"Personal","installed":true,"enabled":true,"status":"ready",
        "auth":{"status":"authenticated","email":"sam@example.org","canLogout":true},"models":[{"slug":"sonnet"}]},
       {"instanceId":"claudeAgent_work","driver":"claudeAgent","displayName":"Work","installed":true,"enabled":true,"status":"ready",
        "auth":{"status":"authenticated","email":"work@example.org"},"models":[{"slug":"sonnet"}]}]}
  """.trimIndent()
  private val connection = object : AdminConnection {
    override suspend fun call(method: String, payload: String): String {
      methods += method
      return when (method) {
        "provider.mcpSignIn.start" -> """{"authorizationUrl":"https://auth.example.org/start","signedInAt":null}"""
        "provider.mcpSignIn.complete" -> """{"signedInAt":"2026-07-12T10:00:00Z"}"""
        "server.getConfig", "server.refreshProviders" -> config
        "server.updateSettings" -> {
          if ("defaultModelSelection" in payload) {
            assertTrue("claudeAgent_work" in payload)
            config = config.replaceFirst("claudeAgent", "claudeAgent_work")
          }
          "{}"
        }
        "provider.auth.logout" -> """{"instanceId":"claudeAgent","phase":"idle"}"""
        else -> "{}"
      }
    }
    override fun subscribe(method: String, payload: String) = emptyFlow<String>()
  }
  private val host = AdminHost(Owner(EnvironmentId("home"), 1), "Studio", connection, true, canWriteSettings = true)

  private fun showMcp(hosts: Flow<AdminHost?> = flowOf(host)) {
    compose.setContent {
      FastThemeProvider(dark = dark.value) {
        FastSheetHost { McpSignInAction(McpSignIn(ThreadId("thread"), "session", "Docs")) { hosts } }
      }
    }
    compose.onNodeWithText("Sign in to Docs").performClick()
  }

  @Test fun mcpUsesTheBrowserAndAcceptsOnlyAValidCallback() {
    showMcp()
    compose.onNodeWithText("Open sign-in page").performClick()
    compose.onNodeWithText("Finish sign-in").assertIsNotEnabled()
    compose.runOnIdle {
      val intent = shadowOf(compose.activity).nextStartedActivity
      assertEquals(Intent.ACTION_VIEW, intent.action)
      assertEquals("auth.example.org", intent.data?.host)
    }
    compose.renderBoth("oauth", dark)
    compose.onNodeWithContentDescription("Callback URL").performTextInput("file:///wrong")
    compose.onNodeWithText("Finish sign-in").performClick()
    compose.onNodeWithText("Check the sign-in address", substring = true).assertExists()
    compose.onNodeWithContentDescription("Callback URL").performTextInput("http://localhost/cb?code=test")
    compose.onNodeWithText("Finish sign-in").performClick()
    compose.onNodeWithText("Signed in to Docs").assertIsDisplayed()
    assertEquals(listOf("provider.mcpSignIn.start", "provider.mcpSignIn.complete"), methods)
  }

  @Test fun browserHandoffSurvivesSuspensionAndUsesOnlyTheReconfirmedSession() {
    val hosts = MutableStateFlow<AdminHost?>(host.copy(canOperate = false))
    showMcp(hosts)
    compose.onNodeWithText("Open sign-in page").performClick()
    compose.onNodeWithContentDescription("Callback URL").performTextInput("http://localhost/cb?code=test")
    compose.runOnIdle { hosts.value = null }
    compose.onNodeWithText("Finish sign-in").assertIsNotEnabled()
    compose.runOnIdle { hosts.value = host.copy(owner = Owner(EnvironmentId("home"), 2)) }
    compose.onNodeWithText("Finish sign-in").assertIsNotEnabled()
    val resumed = object : AdminConnection by connection {
      override suspend fun call(method: String, payload: String): String {
        methods += "resumed"
        return connection.call(method, payload)
      }
    }
    compose.runOnIdle { hosts.value = host.copy(connection = resumed, canOperate = false) }
    compose.onNodeWithText("Open sign-in page").performClick()
    compose.onNodeWithText("Finish sign-in").performClick()
    compose.onNodeWithText("Signed in to Docs").assertIsDisplayed()
    assertEquals(listOf("provider.mcpSignIn.start", "resumed", "provider.mcpSignIn.complete"), methods)
  }

  @Test fun cancelIsLocalAndNeverCompletesSignIn() {
    showMcp()
    compose.onNodeWithText("Open sign-in page").performClick()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Finish sign-in").assertDoesNotExist()
    assertEquals(listOf("provider.mcpSignIn.start"), methods)
  }

  @Test fun returningHostDoesNotReopenDismissedAccounts() {
    val hosts = MutableStateFlow(listOf(host))
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { AdminStore(scope, hosts, Dispatchers.Main.immediate) }
      FastThemeProvider(dark = dark.value) { FastSheetHost { ProvidersAdminScreen(store) } }
    }
    compose.onAllNodesWithText("Claude accounts")[0].performClick()
    compose.onNodeWithText("Default · sonnet").assertExists()
    compose.runOnIdle { hosts.value = emptyList() }
    compose.onNodeWithText("Default · sonnet").assertDoesNotExist()
    compose.runOnIdle { hosts.value = listOf(host) }
    compose.onAllNodesWithText("Claude accounts")[0].assertExists()
    compose.onNodeWithText("Default · sonnet").assertDoesNotExist()
  }

  @Test fun claudeAccountsOpenInsideProvidersAndConfirmSignOut() {
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { AdminStore(scope, flowOf(listOf(host)), Dispatchers.Main.immediate) }
      FastThemeProvider(dark = dark.value) { FastSheetHost { ProvidersAdminScreen(store) } }
    }
    compose.onAllNodesWithText("Claude accounts")[0].performClick()
    compose.onNodeWithText("Default · sonnet").assertIsDisplayed()
    compose.renderBoth("accounts", dark)
    compose.onNodeWithText("Switch").performScrollTo().performClick()
    compose.onNodeWithText("Default · sonnet").assertExists()
    compose.renderBoth("switched", dark)
    compose.onNodeWithText("Add account").performScrollTo().performClick()
    compose.onNodeWithContentDescription("Account name").performScrollTo().performTextInput("Second")
    compose.onNodeWithContentDescription("Config folder").performScrollTo().performTextInput("~/.second")
    compose.onNodeWithText("Add").performScrollTo().performClick()
    compose.onNodeWithText("Sign out").performScrollTo().performClick()
    compose.onNodeWithText("Sign out s***@example.org?").assertExists()
    assertTrue("provider.auth.logout" !in methods)
    compose.onNodeWithText("Sign out").performClick()
    compose.runOnIdle {
      assertEquals(2, methods.count { it == "server.updateSettings" })
      assertEquals(1, methods.count { it == "provider.auth.logout" })
    }
  }
}
