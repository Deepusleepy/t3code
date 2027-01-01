package dev.deepu.fast.app.peers

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.admin.renderBoth
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.core.*
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.peers.*
import kotlin.test.assertEquals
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
class PeerLinksSheetTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val dark = mutableStateOf(false)
  private var answers = 0
  private val request = PeerRequest(ThreadId("thread"), ItemId("item"), "Review the changes on Studio")
  private val item = TurnItem.LinkRequest(
    ItemHeader(request.itemId, null, null, null, null, 1, ItemStatus.Waiting, null, Timestamp(1), Timestamp(1), Timestamp.None, false, null),
    request.reason, request, "pending",
  )
  private val feed = MutableStateFlow(listOf(item))
  private var relinks = 0
  private val connection = object : AdminConnection {
    override suspend fun call(method: String, payload: String): String = when (method) {
      "peerLinks.list" -> """{"links":[
        {"environmentId":"studio","label":"Studio","access":"read-only","status":"reachable","urls":["https://studio.example"]},
        {"environmentId":"work","label":"Office","access":"read-only","status":"expired","urls":["https://office.example"]}
      ]}"""
      "peerLinks.answerRequest" -> { answers++; "null" }
      "peerLinks.link" -> { relinks++; """{"environmentId":"work","access":"read-only"}""" }
      else -> error("Unexpected RPC")
    }
    override fun subscribe(method: String, payload: String) = emptyFlow<String>()
  }

  private fun show(write: Boolean = true) {
    val host = AdminHost(Owner(EnvironmentId("home"), 1), "Laptop", connection, false,
      canOperate = false, canReadPeers = true, canWritePeers = write)
    compose.setContent {
      FastThemeProvider(dark = dark.value) {
        FastSheetHost {
          PeerRequestAction(feed.collectAsState().value.single().pending) { scope ->
            PeerLinksStore(scope, flowOf(host), Dispatchers.Main.immediate) { feed }
          }
        }
      }
    }
    compose.onNodeWithText("Review link request").performClick()
  }

  @Test fun existingLinkAndExpiredPeerRequireSeparateDecisions() {
    show()
    compose.onNodeWithText("Approve existing link").assertIsDisplayed()
    compose.renderBoth("peers", dark)
    compose.onNodeWithText("Approve existing link").performClick()
    compose.onNodeWithText("Link request").assertDoesNotExist()
    compose.onNodeWithText("Re-link").performScrollTo().performClick()
    compose.onNodeWithText("Confirm re-link").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Fresh pairing code").performScrollTo().performTextInput("test")
    compose.onNodeWithText("Confirm re-link").performScrollTo().performClick()
    compose.onNodeWithText("Done").performScrollTo().performClick()
    compose.onNodeWithText("Linked computers").assertDoesNotExist()
    assertEquals(1, answers)
    assertEquals(1, relinks)
  }

  @Test fun cancelNewLinkThenShowSafeFailureForExistingLink() {
    show()
    compose.onNodeWithText("Link another computer").performScrollTo().performClick()
    compose.onNodeWithContentDescription("Pairing code").performScrollTo().performTextInput("one-time")
    compose.onNodeWithText("Cancel").performScrollTo().performClick()
    compose.onNodeWithContentDescription("Pairing code").assertDoesNotExist()
    compose.onNodeWithText("Approve existing link").performScrollTo().performClick()
    compose.onNodeWithText("Link request").assertDoesNotExist()
    compose.onNodeWithText("Couldn’t link", substring = true).assertDoesNotExist()
    compose.runOnIdle { feed.value = listOf(item.copy(pending = null, linkStatus = "failed")) }
    compose.onNodeWithText("Review link request").assertDoesNotExist()
    compose.onNodeWithText("Couldn’t link the computer. Check the connection and ask for a new link request.").assertIsDisplayed()
    compose.onNodeWithText("Link request").assertDoesNotExist()
    compose.renderBoth("peer-failure", dark)
    assertEquals(1, answers)
  }

  @Test fun readOnlySessionHasNoApprovalControls() {
    show(false)
    compose.onNodeWithText("Link request").assertExists()
    compose.onNodeWithText("Approve existing link").assertDoesNotExist()
    compose.onNodeWithText("Deny").assertDoesNotExist()
    compose.onNodeWithText("Re-link").assertDoesNotExist()
  }
}
