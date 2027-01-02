package dev.deepu.fast.app.admin

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.admin.*
import java.io.File
import kotlin.test.assertEquals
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
  private var updateStatus = "failed"
  private var hideFlow = false

  private inner class Computer(val name: String, val installed: Boolean) : AdminConnection {
    val host = AdminHost(Owner(EnvironmentId(name), 1), name, this, true)
    val auth = """{"instanceId":"work","flowId":"flow","phase":"waiting","interaction":{"type":"deviceCode","url":"https://example.org/login?state=private","userCode":"CODE-1234"}}"""
    val install = """{"driver":"codex","phase":"downloading","operationId":"op","downloadedBytes":5,"totalBytes":10}"""

    val server = if (installed) {
      """{"docs":{"transport":{"type":"http","url":"https://docs.example.org/mcp?key=private","headers":[{"name":"Authorization","value":"private","sensitive":true}]}}}"""
    } else {
      """{"files":{"transport":{"type":"stdio","command":"npx","args":["-y","files-mcp"],"env":[{"name":"FILES_KEY","valueRedacted":true,"sensitive":true}]}}}"""
    }

    val config = """
          {"settings":{"providerInstances":{"work":{"driver":"codex"}},"mcpServers":$server},
          "providers":[{"driver":"codex","instanceId":"work","displayName":"Codex","installed":$installed,"enabled":true,
            "version":${if (installed) "\"1.4.2\"" else "null"},"status":"ready","auth":{"status":"unauthenticated","email":"sam@example.org"},
            "versionAdvisory":{"canUpdate":true,"latestVersion":"1.5.0"},"setup":{"canInstall":true,"canAuthenticate":true}}]}
        """.trimIndent()

    override suspend fun call(method: String, payload: String): String {
      calls += "$name $method $payload"
      return when (method) {
        "server.getConfig" -> config
        "tools.agentMcpServers" -> """{"servers":[]}"""
        "server.updateProvider" -> """{"providers":[{"instanceId":"work","driver":"codex","updateState":{"status":"$updateStatus","output":"private"}}]}"""
        "provider.auth.start" -> if (hideFlow) auth.replace("\"flow\"", "null") else auth
        "provider.auth.cancel" -> auth.replace("waiting", "cancelled")
        "provider.install.start" -> install
        "provider.install.cancel" -> install.replace("downloading", "cancelled")
        else -> "{}"
      }
    }

    override fun subscribe(method: String, payload: String) = if (method == "subscribeServerConfig") {
      flowOf("""{"version":1,"type":"snapshot","config":$config}""")
    } else MutableSharedFlow<String>()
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

  private fun renderBoth(name: String) = compose.renderBoth(name, dark)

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
    compose.onNodeWithContentDescription("Back").performClick()
    compose.onNodeWithText("Add server").performClick()
    compose.onNodeWithText("URL").performClick()
    compose.onNodeWithContentDescription("Server name").performTextInput("search")
    compose.onNodeWithContentDescription("Server URL").performTextInput("https://search.example.org/mcp")
    compose.onNodeWithText("Save").performScrollTo().performClick()
    compose.runOnIdle { assertTrue(calls.any { it.startsWith("Laptop server.updateSettings") && "\"search\"" in it }) }
    compose.onNodeWithText("Remove").performClick()
    compose.onNodeWithText("Remove files?").assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.runOnIdle { assertTrue(calls.none { "\"files\":null" in it }) }
  }

  @Test fun showsUpdateOutcomesEvenWhenTheNextSnapshotHasNoUpdateState() {
    show(true)
    compose.onNodeWithText("Update").performClick()
    compose.onNodeWithText("Update failed").assertIsDisplayed()
    compose.onNodeWithText("private", substring = true).assertDoesNotExist()
    updateStatus = "unchanged"
    compose.onNodeWithText("Update").performClick()
    compose.onNodeWithText("Version unchanged").assertIsDisplayed()
  }

  @Test fun signInWithoutAFlowCanAlwaysBeDismissedLocally() {
    hideFlow = true
    show(true)
    compose.onNodeWithText("Sign in").performClick()
    compose.onNodeWithText("Cancel sign-in").assertIsEnabled().performClick()
    compose.onNodeWithText("Cancel sign-in").assertDoesNotExist()
    compose.runOnIdle { assertTrue(calls.none { "provider.auth.cancel" in it }) }
  }

  @Test fun providerAccountSharesItsHeadingButInstallationAndAuthenticationStayOnTheirHost() {
    show(true)
    compose.onNodeWithText("sam@example.org").assertDoesNotExist()
    compose.onNodeWithText("s***@example.org").assertIsDisplayed()
    compose.onNodeWithContentDescription("Show email").assertDoesNotExist()
    renderBoth("providers")
    compose.onNodeWithText("Install").performClick()
    compose.onNodeWithText("Downloaded 50%").assertIsDisplayed()
    compose.onNodeWithText("Cancel").performClick()
    compose.onNodeWithText("Sign in").performClick()
    compose.onNodeWithText("CODE-1234", useUnmergedTree = true).assertDoesNotExist()
    compose.onNodeWithText("Copy device code").performClick()
    val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)!!
    assertEquals("CODE-1234", clipboard.primaryClip!!.getItemAt(0).text)
    compose.onNodeWithText("private", substring = true).assertDoesNotExist()
    compose.onNodeWithText("Cancel sign-in").performClick()
    compose.onNodeWithContentDescription("Manage Codex on Studio").performClick()
    compose.onNodeWithText("Disable").performClick()
    compose.onNodeWithText("Disable Codex?").assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.runOnIdle {
      assertTrue(calls.any { it.startsWith("Laptop provider.install.cancel") })
      assertTrue(calls.any { it.startsWith("Studio provider.auth.cancel") })
      assertTrue(calls.none { "server.updateSettings" in it })
    }
  }
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.renderBoth(name: String, dark: MutableState<Boolean>) {
  val directory = System.getenv("ADMIN_RENDER_DIR") ?: return
  for (night in listOf(false, true)) {
    runOnIdle { dark.value = night }
    runOnIdle {
      val view = activity.window.decorView
      val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      view.draw(Canvas(bitmap))
      File(directory, name + (if (night) "-dark.png" else "-light.png")).outputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
      }
      bitmap.recycle()
    }
  }
}
