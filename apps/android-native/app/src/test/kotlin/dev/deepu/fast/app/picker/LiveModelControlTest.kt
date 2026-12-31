package dev.deepu.fast.app.picker

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.ModelFacts
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.RunSettings
import dev.deepu.fast.core.picker.SwitchResult
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadStatus
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-xhdpi")
class LiveModelControlTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)

  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  private fun clickWhenEnabled(text: String) {
    val enabled = hasText(text) and isEnabled()
    rig.waitFor { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(enabled).performClick()
  }

  @Test
  fun typingAndChangingTheNextTurnPreservesTheDraftAndSendsNothing() {
    val ref = rig.pair("Fix scroll jump")
    val handle = rig.core.thread(ref)
    val field = TextFieldState()
    val claims = mutableIntStateOf(0)
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    compose.setContent {
      FastThemeProvider(dark = true) {
        val model by handle.model.collectAsStateWithLifecycle()
        Composer(field, claims, model.composer, model.composer.offer, { error("Unexpected send") }, liveModel = rememberLiveModelControl(rig.core, handle))
      }
    }
    val box = compose.onNode(hasTestTag(TEXT_BOX))
    box.performTextInput("Keep typing")
    compose.onNode(hasText("gpt-5.4")).performClick()
    clickWhenEnabled("GPT-5.3")
    clickWhenEnabled("Permissions")
    compose.onNode(hasText("Ask first")).performClick()
    rig.waitFor { handle.model.value.header.runtime == RuntimeMode.ApprovalRequired }
    compose.onNodeWithText("Apply").assertDoesNotExist()
    compose.onNodeWithContentDescription(PickerWords.CLOSE).performClick()
    rig.waitFor { !rig.shows(PickerWords.OPTIONS) && rig.shows("GPT-5.3") }
    box.assert(hasText("Keep typing"))
    assertEquals(RuntimeMode.ApprovalRequired, handle.model.value.header.runtime)
    assertEquals(listOf("thread.model-selection.set", "thread.runtime-mode.set"), rig.committed())
    assertEquals(emptyList<String>(), rig.world.ledger.texts())
    handle.close()
  }

  @Test
  @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
  fun theSameFocusedEditorGrowsAboveTheActionsAndShrinksBackForStop() {
    val ref = rig.pair()
    val handle = rig.core.thread(ref)
    val field = TextFieldState()
    val claims = mutableIntStateOf(0)
    val images = mutableStateOf(HeldImages.NONE)
    val sent = mutableListOf<SendOffer>()
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    compose.setContent {
      FastThemeProvider {
        val model by handle.model.collectAsStateWithLifecycle()
        Composer(field, claims, model.composer, model.composer.offer, { sent.add(it) },
          onAttach = { images.value = HeldImages(emptyList(), 1) }, images = images.value,
          liveModel = rememberLiveModelControl(rig.core, handle))
      }
    }
    val input = compose.onNodeWithTag(TEXT_BOX)
    val attach = compose.onNodeWithContentDescription("Attach")
    val send = compose.onNodeWithContentDescription("Send")
    val model = compose.onNodeWithText("gpt-5.4")
    for (action in listOf(attach, send, model)) action.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    send.assertIsNotEnabled()
    input.performClick().performTextInput("Hi")
    val compact = attach.fetchSemanticsNode().boundsInRoot
    assertEquals(compact.center.y, input.fetchSemanticsNode().boundsInRoot.center.y, 1f)
    input.performTextInput("\nAnd one more thing")
    input.assertIsFocused()
    assertTrue(input.fetchSemanticsNode().boundsInRoot.bottom <= attach.fetchSemanticsNode().boundsInRoot.top)
    assertEquals(attach.fetchSemanticsNode().boundsInRoot.top, model.fetchSemanticsNode().boundsInRoot.top, 1f)
    attach.performClick()
    send.assertIsNotEnabled()
    compose.runOnIdle { images.value = HeldImages.NONE }
    send.assertIsEnabled().performClick()
    assertEquals(listOf(SendOffer.Send), sent)
    input.performTextClearance()
    assertEquals(compact, attach.fetchSemanticsNode().boundsInRoot)
    rig.world.work(ref.threadId.value)
    val stop = hasContentDescription("Stop run")
    rig.waitFor { compose.onAllNodes(stop).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(stop).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
    rig.waitFor { "run.interrupt" in rig.committed() }
    handle.close()
  }

  @Test
  fun providerRailFiltersModelsAndKeepsTheOptionsInPlace() {
    val models = List(24) { ModelFacts("model-$it", "Model $it", null, null, it == 0, it == 1, false) }
    val provider = ProviderFacts("agy", "antigravity", "Antigravity", true, true, null, emptyList(), true, models)
    val providers = listOf(provider, provider.copy(instanceId = "other", driver = "codex", label = "Codex", models = listOf(models.first().copy(label = "Other"))))
    val selection = mutableStateOf(RunSettings(ModelPick("agy", "model-0"), RuntimeMode.FullAccess))
    compose.setContent {
      FastThemeProvider {
        PickerBody(providers, emptySet(), selection.value, listOf(RuntimeMode.FullAccess), null, true,
          onPick = { selection.value = it }, onFavorite = { _, _ -> }, onRefresh = {}, onClose = {})
      }
    }
    val options = compose.onNodeWithText(PickerWords.OPTIONS)
    val pinned = options.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    compose.onNodeWithText("Default").assertIsSelected()
    compose.onNodeWithText("Legacy").assertIsDisplayed()
    compose.onNodeWithContentDescription("Codex").performClick().assertIsSelected()
    compose.onNodeWithText("Other").assertIsDisplayed()
    compose.onNodeWithContentDescription("Antigravity").performClick()
    compose.onNodeWithContentDescription(PickerWords.SEARCH).performTextInput("MODEL-23")
    compose.onNodeWithText("Model 0").assertDoesNotExist()
    compose.onNodeWithText("Model 23").performClick().assertIsSelected()
    assertEquals("model-23", selection.value.model?.model)
    compose.onNodeWithContentDescription(PickerWords.CLEAR).performClick()
    compose.onNodeWithText("Model 0").assertIsDisplayed()
    assertEquals(pinned, options.fetchSemanticsNode().boundsInRoot)
  }

  @Test
  fun optionsAccumulateImmediatelyAndRepeatedBackClosesOnce() {
    rig.world.codexCapabilities = Json.parseToJsonElement("""{"optionDescriptors":[
      {"id":"fast","label":"Fast","type":"boolean"},
      {"id":"serviceTier","label":"Service tier","type":"select","options":[{"id":"priority","label":"Priority"}]}
    ]}""") as JsonObject
    val ref = rig.pair()
    val selection = mutableStateOf(RunSettings(ModelPick("codex", "gpt-5.4"), RuntimeMode.FullAccess))
    var closed = 0
    compose.setContent {
      FastThemeProvider {
        ModelPicker(rig.core, ref.environmentId, null, "/work/project-site", selection.value, { closed++ }) { _, base, target, _ ->
          assertEquals(selection.value, base)
          selection.value = target
          SwitchResult()
        }
      }
    }
    rig.waitFor("Fast")
    compose.onNodeWithContentDescription("Fast").performClick().assertIsOn()
    rig.waitFor { selection.value.model?.options?.size == 1 }
    assertEquals(OptionValue.Flag(true), selection.value.model?.options?.single()?.value)
    clickWhenEnabled("Service tier")
    compose.onNodeWithText("Priority").performClick()
    compose.runOnIdle {
      assertEquals(listOf(OptionValue.Flag(true), OptionValue.Text("priority")), selection.value.model?.options?.map { it.value })
    }
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(80)
    assertEquals(0, closed)
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.mainClock.autoAdvance = true
    compose.onNodeWithText(PickerWords.OPTIONS).assertDoesNotExist()
    assertEquals(1, closed)
  }

  @Test fun light() = capture(false)
  @Test fun dark() = capture(true)

  private fun capture(dark: Boolean) {
    val folder = System.getenv("PICKER_SHOTS")
    org.junit.Assume.assumeNotNull(folder)
    val look = if (dark) "dark" else "light"
    fun shot(name: String, sheet: Boolean = false) {
      compose.runOnIdle {
        val window = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        window.draw(canvas)
        if (sheet) ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
        File(folder, "$name-$look.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
    rig.world.codexCapabilities = Json.parseToJsonElement("""{"optionDescriptors":[
      {"id":"reasoningEffort","label":"Effort","type":"select","options":[{"id":"high","label":"High","isDefault":true}]},
      {"id":"fast","label":"Fast","type":"boolean"}
    ]}""") as JsonObject
    rig.pair()
    rig.show(dark = dark)
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithText("Fix scroll jump").performClick()
    rig.waitFor("gpt-5.4")
    shot("compact")
    compose.onNodeWithTag(TEXT_BOX).performTextInput("Check the layout on small screens.\nKeep the keyboard open.")
    shot("expanded")
    compose.onNodeWithText("gpt-5.4").performClick()
    rig.waitFor("Effort")
    shot("picker", true)
  }
}
