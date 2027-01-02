package dev.deepu.fast.app.picker

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.semantics.SemanticsProperties
import dev.deepu.fast.app.thread.ThreadChrome
import dev.deepu.fast.core.attach.LocalImage
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.ModelFacts
import dev.deepu.fast.core.facts.ModelFavorite
import dev.deepu.fast.core.facts.OptionDescriptor
import dev.deepu.fast.core.facts.OptionType
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.RunSettings
import dev.deepu.fast.core.picker.SwitchResult
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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

  private val modelButton = hasContentDescription("Model, GPT-5.4", ignoreCase = true)
  private fun modelControl() = compose.onNode(modelButton)

  @Test
  fun restingComposerSwipesThroughFavoritesButLeavesTheFocusedDraftAlone() {
    rig.world.favorites = Json.parseToJsonElement("""[{"provider":"codex","model":"gpt-5.4"},{"provider":"codex","model":"gpt-5.3"}]""").jsonArray
    val ref = rig.pair()
    val handle = rig.core.thread(ref)
    val field = TextFieldState()
    val claims = mutableIntStateOf(0)
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    compose.setContent {
      FastThemeProvider {
        val model by handle.model.collectAsStateWithLifecycle()
        Composer(field, claims, model.composer, model.composer.offer, { error("Unexpected send") }, liveModel = rememberLiveModelControl(rig.core, handle))
      }
    }
    val input = compose.onNodeWithTag(TEXT_BOX)
    input.assertIsNotFocused()
    input.performTouchInput { swipeLeft() }
    compose.waitForIdle()
    input.assertIsNotFocused()
    rig.waitFor { compose.onAllNodes(hasContentDescription("Model, GPT-5.3", ignoreCase = true) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    input.performTouchInput { swipeRight() }
    rig.waitFor { compose.onAllNodes(modelButton and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    input.performTextInput("Keep this")
    input.performTouchInput { swipeLeft() }
    input.assertIsFocused().assert(hasText("Keep this"))
    assertEquals(List(2) { "thread.model-selection.set" }, rig.committed())
    handle.close()
  }

  @Test
  fun fastBoltAndUltracodeChevronsFollowSupportedOptionsAndNameBothModes() {
    val descriptors = listOf("fastMode", "ultracode").map { OptionDescriptor(it, it, OptionType.Boolean, null, null, emptyList()) }
    val model = ModelFacts("opus", "Claude Opus", null, null, true, false, false, descriptors = descriptors)
    val pick = ModelPick("claude", "opus", descriptors.map { ModelOption(it.id, OptionValue.Flag(true)) })
    val modes = pick.usageModes(model, "claude")
    assertEquals(UsageModes(true, true), modes)
    assertEquals("Model, Opus, Fast mode, Ultracode, higher usage", modes.label("Opus"))
    assertEquals(UsageModes(true, false), pick.usageModes(model.copy(descriptors = descriptors.take(1)), "claude"))
    assertEquals(UsageModes(false, false), pick.copy(options = emptyList()).usageModes(model, "claude"))
    assertEquals(UsageModes(false, false), pick.copy(model = "other").usageModes(model, "claude"))
  }

  @Test
  fun theSameFooterLeavesRoomForFiveModelsAtNormalType() {
    val models = List(12) { ModelFacts("m$it", "Model $it", null, null, false, false, false) }
    val providers = listOf(3, 4, 5, 12).map { count ->
      ProviderFacts("p$count", "codex", "Provider $count", true, true, null, emptyList(), true, models.take(count))
    }
    compose.setContent {
      FastThemeProvider {
        PickerBody(providers, emptySet(), RunSettings(ModelPick("p3", "m0"), RuntimeMode.FullAccess),
          listOf(RuntimeMode.FullAccess), null, true, { error("Unexpected pick") }, { _, _ -> }, {}, {})
      }
    }
    val panel = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL))
    for ((count, height) in listOf(3 to 272, 4 to 320, 5 to 368, 12 to 368)) {
      compose.onNodeWithContentDescription("Provider $count, p$count").performClick()
      panel.assertHeightIsEqualTo(height.dp)
      compose.onNodeWithText("Model ${minOf(count, 5) - 1}").assertIsDisplayed()
      compose.onNodeWithText("Full access").assertHeightIsEqualTo(48.dp)
    }
  }

  @Test
  @Config(sdk = [34], qualifiers = "w320dp-h460dp-xhdpi")
  fun tightPickerFoldsTheTrayWithoutReplacingTheDraftOrMovingItsCursor() = checkFoldedTray("Draft")

  @Test
  fun multilinePickerStaysAgainstTheComposerWhenAttachmentsFold() = checkFoldedTray("First line\nSecond line")

  private fun checkFoldedTray(draft: String) {
    val ref = rig.pair()
    val handle = rig.core.thread(ref)
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    val field = TextFieldState(draft, TextRange(2))
    val images = HeldImages(listOf(LocalImage("id", "Photo", "image/png", 16, 2, 2, "", "")), 1)
    val claims = mutableIntStateOf(0)
    compose.setContent {
      FastThemeProvider {
        val model by handle.model.collectAsStateWithLifecycle()
        ThreadChrome(top = {}, bottom = {
          Composer(field, claims, model.composer, model.composer.offer, { error("Unexpected send") },
            images = images, liveModel = rememberLiveModelControl(rig.core, handle))
        }, content = { _, _ -> })
      }
    }
    val photo = compose.onNodeWithContentDescription("Photo")
    photo.assertWidthIsEqualTo(96.dp)
    modelControl().performClick()
    compose.onNodeWithContentDescription("2 attachments").assertIsDisplayed()
    photo.assertWidthIsEqualTo(32.dp)
    if ('\n' in draft) {
      val picker = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL))
      val composerTop = compose.onNodeWithTag(TEXT_BOX).onParent().getUnclippedBoundsInRoot().top
      val gap = composerTop - picker.getUnclippedBoundsInRoot().bottom
      assertEquals(8.dp, gap)
    }
    compose.onNodeWithContentDescription(PickerWords.CLOSE).performClick()
    photo.assertWidthIsEqualTo(96.dp)
    compose.onNodeWithContentDescription("Preparing an attachment").assertIsDisplayed()
    compose.onNodeWithTag(TEXT_BOX).assert(hasText(draft))
    assertEquals(TextRange(2), field.selection)
    handle.close()
  }

  @Test
  fun swipingTheListIncludesFavoritesAndSearchRestoresTheBrowsedProvider() {
    val row = ModelFacts("opus", "Claude Opus", null, null, false, false, false)
    val first = ProviderFacts("claude", "claude", "Claude", true, true, null, emptyList(), true, listOf(row))
    val other = first.copy(instanceId = "codex", driver = "codex", label = "Codex", models = listOf(row.copy(slug = "gpt", label = "GPT")))
    compose.setContent {
      FastThemeProvider {
        PickerBody(listOf(first, other), setOf(ModelFavorite("codex", "gpt")), RunSettings(ModelPick("claude", "opus"), RuntimeMode.FullAccess),
          listOf(RuntimeMode.FullAccess), null, true, { error("Browsing cannot select a model") }, { _, _ -> }, {}, {})
      }
    }
    fun swipeTab(label: String, step: Int) {
      compose.onNode(hasScrollToIndexAction()).performTouchInput { swipe(center, center - Offset(step * width * .35f, 0f)) }
      compose.onNodeWithContentDescription(label).assertIsSelected()
    }
    swipeTab(PickerWords.FAVORITES, -1)
    compose.onNodeWithText("GPT").assertIsNotSelected()
    swipeTab("Claude", 1)
    swipeTab("Codex", 1)
    val search = compose.onNodeWithContentDescription(PickerWords.SEARCH)
    search.performClick()
    compose.onNodeWithText("GPT").assertIsDisplayed()
    search.performTextInput("opus")
    compose.onNodeWithText("Opus").assertIsSelected()
    compose.onNodeWithContentDescription(PickerWords.CLEAR).performClick()
    compose.onNodeWithText("GPT").assertIsDisplayed()
    compose.onNodeWithContentDescription("Codex").assertIsSelected()
  }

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
    modelControl().performClick()
    clickWhenEnabled("GPT-5.3")
    clickWhenEnabled("Permissions")
    compose.onNode(hasText("Ask first")).performClick()
    rig.waitFor { handle.model.value.header.runtime == RuntimeMode.ApprovalRequired }
    compose.onNodeWithText("Apply").assertDoesNotExist()
    compose.onNodeWithContentDescription(PickerWords.CLOSE).performClick()
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && compose.onAllNodes(hasContentDescription("Model, GPT-5.3", ignoreCase = true)).fetchSemanticsNodes().isNotEmpty() }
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
    val model = modelControl()
    for (action in listOf(attach, send, model)) action.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    send.assertIsNotEnabled()
    val empty = attach.fetchSemanticsNode().boundsInRoot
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
    assertEquals(empty, attach.fetchSemanticsNode().boundsInRoot)
    rig.world.work(ref.threadId.value)
    val stop = hasContentDescription("Stop")
    rig.waitFor { compose.onAllNodes(stop).fetchSemanticsNodes().isNotEmpty() }
    assertEquals(empty, attach.fetchSemanticsNode().boundsInRoot)
    input.performTextInput("Queue this")
    compose.onNode(stop).assertDoesNotExist()
    input.performTextClearance()
    compose.onNode(stop).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
    rig.waitFor { "run.interrupt" in rig.committed() }
    handle.close()
  }

  @Test
  @Config(sdk = [34], qualifiers = "w320dp-h280dp-xhdpi")
  fun compactPickerPinsPermissionsAndRestoresSearchAndScrollAfterSettings() {
    val models = List(24) { ModelFacts("model-$it", "Model $it", null, null, it == 0, it == 1, false) }
    val provider = ProviderFacts("agy", "antigravity", "Antigravity", true, true, null, emptyList(), true, models)
    val providers = listOf(provider, provider.copy(instanceId = "other", driver = "codex", label = "Codex", models = listOf(models.first().copy(label = "Other"))))
    val selection = mutableStateOf(RunSettings(ModelPick("agy", "model-0"), RuntimeMode.FullAccess))
    compose.setContent {
      FastThemeProvider {
        PickerBody(providers, setOf(ModelFavorite("other", "model-0")), selection.value, listOf(RuntimeMode.FullAccess), PickerWords.NEXT_TURN, true, running = true,
          onPick = { selection.value = it }, onFavorite = { _, _ -> }, onRefresh = {}, onClose = {})
      }
    }
    val options = compose.onNodeWithText(PickerWords.PERMISSIONS)
    val list = compose.onNode(hasScrollToIndexAction())
    compose.onNodeWithText("Model 0").assertIsSelected()
    compose.onNodeWithText("Legacy").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    compose.onNodeWithContentDescription("Codex").performClick().assertIsSelected()
    compose.onNodeWithText("Other").assertIsDisplayed().assertIsNotEnabled()
    compose.onNodeWithText(PickerWords.SAME_PROVIDER).assertIsDisplayed()
    options.assertIsDisplayed()
    compose.onNodeWithContentDescription(PickerWords.FAVORITES).performClick()
    compose.onNodeWithText("Other").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Antigravity").performClick()
    compose.onNodeWithContentDescription(PickerWords.SEARCH).performClick().performTextInput("MODEL-23")
    options.assertDoesNotExist()
    compose.onNodeWithText("Model 0").assertDoesNotExist()
    compose.onNodeWithContentDescription(PickerWords.OPTIONS).performClick()
    compose.onNodeWithText("Models").performClick()
    compose.onNodeWithContentDescription(PickerWords.SEARCH).assert(hasText("MODEL-23"))
    compose.onNodeWithText("Model 23").performClick().assertIsSelected()
    assertEquals("model-23", selection.value.model?.model)
    compose.onNodeWithContentDescription(PickerWords.CLEAR).performClick()
    compose.onNodeWithText("Model 0").assertIsDisplayed()
    val footer = options.fetchSemanticsNode().boundsInRoot
    list.performScrollToIndex(20)
    compose.onNodeWithContentDescription(PickerWords.OPTIONS).performClick()
    compose.onNodeWithText("Models").performClick()
    compose.onNodeWithText("Model 20").assertIsDisplayed()
    assertEquals(footer, options.fetchSemanticsNode().boundsInRoot)
    options.assertIsDisplayed()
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
    var saved = 0
    compose.setContent {
      FastThemeProvider {
        ModelPicker(rig.core, ref.environmentId, null, "/work/project-site", selection.value, { closed++ }) { _, base, target, _ ->
          saved++
          assertEquals(selection.value, base)
          selection.value = target
          SwitchResult()
        }
      }
    }
    clickWhenEnabled("GPT-5.4")
    compose.onNodeWithContentDescription(PickerWords.OPTIONS).performClick()
    compose.runOnIdle { assertEquals(0, saved) }
    clickWhenEnabled("Fast mode")
    compose.onNodeWithText("Fast mode").assertIsOn()
    rig.waitFor { selection.value.model?.options?.size == 1 }
    assertEquals(OptionValue.Flag(true), selection.value.model?.options?.single()?.value)
    clickWhenEnabled("Service tier")
    compose.onNodeWithText("Priority").performClick()
    compose.runOnIdle {
      assertEquals(listOf(OptionValue.Flag(true), OptionValue.Text("priority")), selection.value.model?.options?.map { it.value })
    }
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    clickWhenEnabled("Permissions")
    compose.onNodeWithText("Ask first").assertIsDisplayed()
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.onNodeWithText("Ask first").assertDoesNotExist()
    compose.onNodeWithText(PickerWords.PERMISSIONS).assertIsDisplayed()
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.onNodeWithText("GPT-5.4").assertIsSelected()
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(80)
    assertEquals(0, closed)
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.mainClock.autoAdvance = true
    compose.onNodeWithText(PickerWords.PERMISSIONS).assertDoesNotExist()
    assertEquals(1, closed)
  }

  @Test
  fun backWhileCheckingAProviderSavesOnceAndReopensOnThatProvider() = withHeldLimits {
    pickClaude()
    compose.onNodeWithText("Opus").assertIsNotSelected()
    compose.onNodeWithText(PickerWords.PENDING).assertIsDisplayed()
    backTwice()
    assertEquals(0, closes)
    answer("claude")
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && closes == 1 }
    assertEquals(listOf(RunSettings(ModelPick("claude", "opus"), RuntimeMode.FullAccess)), saves)
    compose.runOnIdle { open.value = true }
    rig.waitFor("Opus")
    compose.onNodeWithText("Opus").assertIsSelected()
    assertEquals(1, closes)
  }

  @Test
  fun delayedLimitsRequireAnExplicitPermissionAndIgnoreThePreviousProvider() = withHeldLimits {
    pickClaude()
    backTwice()
    answer("claude", """{"limits":[{"mode":"full-access","reason":"Choose a safer mode"}]}""")
    rig.waitFor("Choose a safer mode")
    answer("codex")
    compose.onNodeWithText("Choose a safer mode").assertIsDisplayed()
    assertEquals(emptyList<RunSettings>(), saves)
    assertEquals(0, closes)
    clickWhenEnabled("Permissions")
    compose.onNodeWithText("Ask first").performClick()
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && saves.isNotEmpty() }
    assertEquals(listOf(RunSettings(ModelPick("claude", "opus"), RuntimeMode.ApprovalRequired)), saves)
  }

  @Test
  fun failedCheckKeepsTheExplanationUntilCancel() = withHeldLimits {
    pickClaude()
    backTwice()
    answer("claude", "{}")
    rig.waitFor("Couldn’t confirm with the host. Try again.")
    compose.onNodeWithContentDescription(PickerWords.CANCEL).performClick()
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) && closes == 1 }
    assertTrue(saves.isEmpty())
  }

  private inner class HeldLimits {
    val open = mutableStateOf(true)
    val saves = mutableListOf<RunSettings>()
    var closes = 0
    val listeners = ConcurrentHashMap<Int, WireListener>()
    val limits = "server.getProviderRuntimeModeLimits"

    fun pickClaude() {
      rig.waitFor { rig.host.requestsFor(limits).isNotEmpty() && compose.onAllNodes(hasContentDescription("Claude")).fetchSemanticsNodes().isNotEmpty() }
      compose.onNodeWithContentDescription("Claude").performClick()
      clickWhenEnabled("Opus")
      compose.waitForIdle()
      rig.waitFor { rig.host.requestsFor(limits).any { it.payload["instanceId"] == JsonPrimitive("claude") } }
    }

    fun backTwice() {
      val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
      compose.runOnIdle { repeat(2) { dialog.onBackPressedDispatcher.onBackPressed() } }
      compose.waitForIdle()
    }

    fun answer(provider: String, result: String = """{"limits":[]}""") {
      val request = rig.host.requestsFor(limits).single { it.payload["instanceId"] == JsonPrimitive(provider) }
      listeners.getValue(request.connection).onMessage(HostWire.exitSuccess(request.id, Json.parseToJsonElement(result)))
    }
  }

  private fun withHeldLimits(test: HeldLimits.() -> Unit) {
    val held = HeldLimits()
    val scope = coreScope()
    val sockets = WireSocketFactory { url, headers, listener ->
      rig.host.open(url, headers, listener).also { held.listeners[(it as FakeHost.Connection).index] = listener }
    }
    val core = T3Core(corePlatform(File(compose.activity.filesDir, "held"), InMemoryVault(), sockets, rig.host, scope, { "test" }))
    try {
      core.startInFront()
      core.pairNow(rig.world)
      rig.host.onCall("server.getConfig") {
        val config = rig.world.config()
        val providers = config.getValue("providers").jsonArray.map {
          JsonObject(it.jsonObject + mapOf("enabled" to JsonPrimitive(true), "status" to JsonPrimitive("ready")))
        }
        Reply.Success(JsonObject(config + ("providers" to JsonArray(providers))))
      }
      rig.host.onCall(held.limits) { Reply.Silent }
      val selection = mutableStateOf(RunSettings(ModelPick("codex", "gpt-5.4"), RuntimeMode.FullAccess))
      compose.setContent {
        FastThemeProvider {
          if (held.open.value) ModelPicker(core, EnvironmentId(rig.world.environment), null, "/work/project-site", selection.value, {
            held.closes++
            held.open.value = false
          }) { _, _, target, _ ->
            held.saves.add(target)
            selection.value = target
            SwitchResult()
          }
        }
      }
      held.test()
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun legacyFastBecomesAnExplicitTierAndStandardClearsIt() {
    rig.world.codexCapabilities = Json.parseToJsonElement("""{"optionDescriptors":[
      {"id":"serviceTier","label":"Service tier","type":"select","options":[{"id":"default","label":"Standard","isDefault":true},{"id":"priority","label":"Fast"}]},
      {"id":"reasoningEffort","label":"Effort","type":"select","options":[{"id":"low","label":"Low","isDefault":true},{"id":"high","label":"High"}]},
      {"id":"thinking","label":"Thinking","type":"boolean"}
    ]}""") as JsonObject
    val ref = rig.pair()
    val thinking = ModelOption("thinking", OptionValue.Flag(true))
    val effort = ModelOption("reasoningEffort", OptionValue.Text("high"))
    val options = listOf(ModelOption("fastMode", OptionValue.Flag(true)), ModelOption("obsolete", OptionValue.Text("old")), thinking)
    val selection = mutableStateOf(RunSettings(ModelPick("codex", "gpt-5.4", options), RuntimeMode.FullAccess))
    compose.setContent {
      FastThemeProvider {
        ModelPicker(rig.core, ref.environmentId, null, "/work/project-site", selection.value, {}) { _, _, target, _ ->
          selection.value = target
          SwitchResult()
        }
      }
    }
    compose.onNodeWithContentDescription(PickerWords.OPTIONS).performClick()
    rig.waitFor("Service tier")
    compose.onNodeWithText("Service tier").assert(hasText("Fast"))
    clickWhenEnabled("Effort")
    compose.onNodeWithText("High").performClick()
    rig.waitFor { rig.shows("High") && effort in selection.value.model?.options.orEmpty() }
    assertEquals(setOf(thinking, effort, ModelOption("serviceTier", OptionValue.Text("priority"))), selection.value.model?.options?.toSet())
    clickWhenEnabled("Service tier")
    compose.onNodeWithText("Standard").performClick()
    compose.runOnIdle {
      assertEquals(setOf(thinking, effort, ModelOption("serviceTier", OptionValue.Text("default"))), selection.value.model?.options?.toSet())
    }
  }

  @Test fun light() = capture(false)
  @Test fun dark() = capture(true)

  private fun capture(dark: Boolean) {
    val folder = System.getenv("PICKER_SHOTS")
    org.junit.Assume.assumeNotNull(folder)
    val look = if (dark) "dark" else "light"
    fun shot(name: String) {
      compose.runOnIdle {
        val window = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        window.draw(canvas)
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
    rig.waitFor { compose.onAllNodes(modelButton).fetchSemanticsNodes().isNotEmpty() }
    shot("compact")
    compose.onNodeWithTag(TEXT_BOX).performTextInput("Check the layout on small screens.\nKeep the keyboard open.")
    shot("expanded")
    modelControl().performClick()
    rig.waitFor("Effort")
    shot("picker")
    clickWhenEnabled(PickerWords.PERMISSIONS)
    compose.onNodeWithText("Ask first").assertIsDisplayed()
    shot("options")
  }
}
