package dev.deepu.fast.app.handoff

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.handoff.HandoffFolder
import dev.deepu.fast.core.handoff.HandoffState
import dev.deepu.fast.core.handoff.HandoffTarget
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.LinkStatus
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandoffSheetTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val web = HandoffFolder(ProjectId("web"), "Storefront", "/projects/store/web")
  private val api = HandoffFolder(ProjectId("api"), "Store API", "/projects/store/api")
  private val desktop = HandoffTarget(EnvironmentId("office"), "Office desktop", listOf(web, api), web.id)
  private val laptop = desktop.copy(environmentId = EnvironmentId("laptop"), label = "Laptop", suggested = null, reason = "Several checkouts match. Pick one.")
  private val offline = desktop.copy(environmentId = EnvironmentId("studio"), label = "Studio", unavailable = "Offline")
  private val dark = mutableStateOf(false)
  private val state = mutableStateOf<HandoffState>(HandoffState.Choosing(listOf(desktop, laptop, offline)))
  private var move: Pair<EnvironmentId, ProjectId?>? = null
  private var opened: ThreadRef? = null
  private var cancelled = false
  private var refreshed = false
  private var adopted = false

  private fun show() {
    compose.setContent {
      FastThemeProvider(dark.value) {
        Box(Modifier.fillMaxSize().background(Fast.colors.screen))
        HandoffSheet(state.value, { env, project -> move = env to project }, { refreshed = true },
          { cancelled = true }, { adopted = true }, {}, { opened = it }, LinkStatus.Online, {})
      }
    }
    compose.mainClock.advanceTimeBy(350)
  }

  private fun action(text: String) = compose.onNode(hasText(text) and hasClickAction())

  @Test fun aHeldRunOnTheOpenThreadBlocksTheMoveBeforeAskingPeers() {
    val ref = rig.pair()
    rig.world.queue(ref.threadId.value, listOf("Review the changes"), paused = true)
    val handle = rig.core.thread(ref)
    try {
      rig.waitForCore { handle.model.value.status == ThreadStatus.Current && handle.model.value.queue.messages.isNotEmpty() }
      compose.setContent { FastThemeProvider { HandoffSheet(rig.core, ref, {}, {}) } }
      rig.waitFor("Send or discard the held message before moving.")
      assertTrue(rig.host.requestsFor("threadHandoff.options").isEmpty())
      assertTrue(rig.host.requestsFor("threadHandoff.start").isEmpty())
    } finally {
      handle.close()
    }
  }

  @Test fun activeTurnCanScheduleAndCancelAScratchMoveWithoutStoppingTheRun() {
    fun success(json: String) = Reply.Success(Json.parseToJsonElement(json))
    val ref = rig.pair()
    rig.world.work(ref.threadId.value)
    val handle = rig.core.thread(ref)
    try {
      rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
      val pending = """{"state":"pending","environmentId":"office","label":"Office","handoffId":"move"}"""
      rig.host.onCall("orchestration.getThreadProjection") {
        val handoff = if (rig.host.requestsFor("threadHandoff.start").isEmpty()) "null" else pending
        success("""{"thread":{"id":"${ref.threadId.value}","handoff":$handoff}}""")
      }
      rig.host.onCall("threadHandoff.options") {
        success("""{"scratch":true,"options":[{"environmentId":"office","label":"Office","projectId":null,"reason":null}]}""")
      }
      rig.host.onCall("threadHandoff.start") { success(pending) }
      rig.host.onCall("threadHandoff.cancel") { success("{}") }
      compose.setContent { FastThemeProvider { HandoffSheet(rig.core, ref, {}, {}) } }
      rig.waitFor("Office")
      action("Move thread").performClick()
      rig.waitFor("Waiting for the turn to finish before moving to Office.")
      assertFalse("projectId" in rig.host.requestsFor("threadHandoff.start").single().payload)
      action("Cancel move").performClick()
      rig.waitFor("The thread stayed on this computer.")
      assertEquals(1, rig.host.requestsFor("threadHandoff.cancel").size)
      assertTrue(rig.host.requestsFor("threadHandoff.adopt").isEmpty())
    } finally {
      handle.close()
    }
  }

  @Test fun sourceCanMoveToAnUnpairedPeerBeforeOpeningItsPairingForm() {
    fun success(json: String) = Reply.Success(Json.parseToJsonElement(json))
    val ref = rig.pair()
    val handle = rig.core.thread(ref)
    try {
      rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
      rig.host.onCall("orchestration.getThreadProjection") { success("""{"thread":{"id":"${ref.threadId.value}"}}""") }
      rig.host.onCall("threadHandoff.options") {
        success("""{"options":[{"environmentId":"office","label":"Office","projectId":"web","reason":null}]}""")
      }
      rig.host.onCall("threadHandoff.start") {
        success("""{"state":"departed","environmentId":"office","label":"Office","threadId":"thread:import:1","handoffId":"move"}""")
      }
      compose.setContent { FastThemeProvider { HandoffSheet(rig.core, ref, {}, { opened = it }) } }
      rig.waitFor("Office")
      action("Move thread").performClick()
      rig.waitFor("Pair with Office")
      assertEquals(1, rig.host.requestsFor("threadHandoff.start").size)
      assertTrue(rig.host.requestsFor("threadHandoff.adopt").isEmpty())
      action("Open thread").assertDoesNotExist()
      action("Pair with Office").performClick()
      rig.waitFor("Pair a host")
      assertNull(opened)
    } finally {
      handle.close()
    }
  }

  @Test fun manualFolderIsScopedToTheChosenComputerAndMovingNeedsExplicitConfirmation() {
    show()
    action("Studio").assertIsNotEnabled()
    action("Office desktop").assertHeightIsAtLeast(48.dp).performClick().assertIsSelected()
    action("Storefront").assertHeightIsAtLeast(48.dp).performClick()
    action("Store API").performClick()
    action("Laptop").performClick()
    compose.onNodeWithText(laptop.reason!!).assertIsDisplayed()
    compose.onNodeWithText("Matched folder").assertDoesNotExist()
    action("Move thread").assertDoesNotExist()
    action("Choose a folder").performClick()
    action("Store API").performClick()
    assertNull(move)
    action("Move thread").assertHeightIsAtLeast(48.dp).performClick()
    assertEquals(laptop.environmentId to api.id, move)
  }

  @Test fun limitedImportOffersOwnershipBeforeMoving() {
    state.value = HandoffState.AwaitingAdoption()
    show()
    action("Move thread").assertDoesNotExist()
    action("Take ownership").performClick()
    assertTrue(adopted)
  }

  @Test fun serverOwnedMoveHasNoCancelAndOpensTheReturnedThread() {
    state.value = HandoffState.Pending("move", desktop.label)
    show()
    action("Cancel move").performClick()
    assertTrue(cancelled)
    compose.runOnIdle { state.value = HandoffState.Departing("move", desktop.label, true) }
    action("Cancel move").assertDoesNotExist()
    compose.runOnIdle { state.value = HandoffState.Failed("Busy", "move") }
    action("Try again").performClick()
    assertTrue(refreshed)
    val destination = ThreadRef(desktop.environmentId, ThreadId("imported"))
    compose.runOnIdle { state.value = HandoffState.Moved("move", desktop.label, destination) }
    action("Open thread").performClick()
    assertEquals(destination, opened)
  }

  @Test fun destinationAndStatusTextStayReadableInBothThemes() {
    fun checkText(text: Color, background: Color) {
      val a = text.luminance()
      val b = background.luminance()
      assertTrue((maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f) >= 4.5f)
    }
    show()
    action("Office desktop").performClick()
    for (theme in listOf(LightTheme, DarkTheme)) {
      val colors = theme.colors
      for (surface in listOf(colors.sheet, colors.groupedCard)) {
        checkText(colors.foreground, surface)
        checkText(colors.foregroundMuted, surface)
        checkText(colors.primaryText, surface)
      }
      checkText(colors.dangerForeground, colors.sheet)
      checkText(colors.primaryForeground, colors.primary)
      checkText(colors.secondaryForeground, colors.secondary)
      compose.runOnIdle { dark.value = colors.isDark }
      action("Storefront").assertIsDisplayed()
      compose.runOnIdle {
        val folder = System.getenv("HANDOFF_SHOTS") ?: return@runOnIdle
        val view = ShadowDialog.getLatestDialog().window!!.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        compose.activity.window.decorView.draw(canvas)
        view.draw(canvas)
        File(folder, if (colors.isDark) "dark.png" else "light.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
  }
}
