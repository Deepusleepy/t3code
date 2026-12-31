package dev.deepu.fast.app.admin

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.admin.*
import java.io.File
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdminScreensTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val dark = mutableStateOf(false)
  private val calls = mutableListOf<String>()

  private inner class Computer(val name: String, val installed: Boolean) : AdminConnection {
    val host = AdminHost(Owner(EnvironmentId(name), 1), name, this, true)
    val auth = """{"instanceId":"work","flowId":"flow","phase":"waiting","interaction":{"type":"deviceCode","url":"https://example.org/login?state=private","userCode":"CODE-1234"}}"""
    val install = """{"driver":"codex","phase":"downloading","operationId":"op","downloadedBytes":5,"totalBytes":10}"""

    val server = if (installed) {
      """{"docs":{"transport":{"type":"http","url":"https://docs.example.org/mcp?key=private","headers":[{"name":"Authorization","value":"private","sensitive":true}]}}}"""
    } else {
      """{"files":{"transport":{"type":"stdio","command":"npx","args":["-y","files-mcp"],"env":[{"name":"FILES_KEY","valueRedacted":true,"sensitive":true}]}}}"""
    }

    override suspend fun call(method: String, payload: String): String {
      calls += "$name $method $payload"
      return when (method) {
        "server.getConfig" -> """
          {"settings":{"providerInstances":{"work":{"driver":"codex"}},"mcpServers":$server},
          "providers":[{"driver":"codex","instanceId":"work","displayName":"Codex","installed":$installed,"enabled":true,
            "version":${if (installed) "\"1.4.2\"" else "null"},"status":"ready","auth":{"status":"unauthenticated","email":"sam@example.org"},
            "versionAdvisory":{"canUpdate":true,"latestVersion":"1.5.0"},"setup":{"canInstall":true,"canAuthenticate":true}}]}
        """.trimIndent()
        "tools.agentMcpServers" -> """{"servers":[]}"""
        "provider.auth.start" -> auth
        "provider.auth.cancel" -> auth.replace("waiting", "cancelled")
        "provider.install.start" -> install
        "provider.install.cancel" -> install.replace("downloading", "cancelled")
        else -> "{}"
      }
    }

    override fun subscribe(method: String, payload: String) = MutableSharedFlow<String>()
  }

  private fun show(providers: Boolean) {
    val hosts = flowOf(listOf(Computer("Studio", true).host, Computer("Laptop", false).host))
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { AdminStore(scope, hosts, Dispatchers.Main.immediate) }
      FastThemeProvider(dark = dark.value) {
        if (providers) ProvidersAdminScreen(store) else McpServersScreen(store)
      }
    }
  }

  private fun renderBoth(name: String) {
    val directory = System.getenv("ADMIN_RENDER_DIR") ?: return
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark.value = night }
      compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(directory, name + (if (night) "-dark.png" else "-light.png")).outputStream().use {
          check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
      }
    }
  }

  @Test fun serversKeepSecretsPrivateAndScopeEditsToTheSelectedHost() {
    show(false)
    compose.onNodeWithText("docs").assertIsDisplayed()
    compose.onNodeWithText("files").assertIsDisplayed()
    compose.onNodeWithText("private", substring = true).assertDoesNotExist()
    renderBoth("mcp")
    compose.onAllNodesWithText("Laptop")[0].performClick()
    compose.onNodeWithText("docs").assertDoesNotExist()
    compose.onNodeWithContentDescription("files enabled").performClick()
    compose.runOnIdle { assertTrue(calls.any { it.startsWith("Laptop server.updateSettings") && "\"enabled\":false" in it }) }
    compose.onNodeWithText("Edit").performClick()
    compose.onNodeWithText("FILES_KEY · Saved privately").assertExists()
    compose.onNodeWithText("Cancel").performScrollTo().performClick()
    compose.onNodeWithText("Add server").performClick()
    compose.onNodeWithText("URL").performClick()
    compose.onNodeWithContentDescription("Server name").performTextInput("search")
    compose.onNodeWithContentDescription("Server URL").performTextInput("https://search.example.org/mcp")
    compose.onNodeWithText("Save").performScrollTo().performClick()
    compose.runOnIdle { assertTrue(calls.any { it.startsWith("Laptop server.updateSettings") && "\"search\"" in it }) }
    compose.onNodeWithText("Remove").performClick()
    compose.onNodeWithText("Remove files?").assertIsDisplayed()
    compose.onNodeWithText("Cancel").performClick()
    compose.runOnIdle { assertTrue(calls.none { "\"files\":null" in it }) }
  }

  @Test fun providerAccountSharesItsHeadingButInstallationAndAuthenticationStayOnTheirHost() {
    show(true)
    compose.onNodeWithText("sam@example.org").assertIsDisplayed()
    renderBoth("providers")
    compose.onNodeWithText("Install").performClick()
    compose.onNodeWithText("Downloaded 50%").assertIsDisplayed()
    compose.onNodeWithText("Cancel").performClick()
    compose.onNodeWithText("Sign in").performClick()
    compose.onNodeWithText("CODE-1234").assertIsDisplayed()
    compose.onNodeWithText("private", substring = true).assertDoesNotExist()
    compose.onNodeWithText("Cancel sign-in").performClick()
    compose.onAllNodesWithText("Disable")[0].performClick()
    compose.onNodeWithText("Disable Codex?").assertIsDisplayed()
    compose.onNodeWithText("Cancel").performClick()
    compose.runOnIdle {
      assertTrue(calls.any { it.startsWith("Laptop provider.install.cancel") })
      assertTrue(calls.any { it.startsWith("Studio provider.auth.cancel") })
      assertTrue(calls.none { "server.updateSettings" in it })
    }
  }
}
