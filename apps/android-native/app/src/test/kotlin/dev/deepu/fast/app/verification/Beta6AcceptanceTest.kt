package dev.deepu.fast.app.verification

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import android.graphics.Canvas
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.graphics.Insets
import androidx.lifecycle.Lifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.cloud.*
import dev.deepu.fast.app.data.*
import dev.deepu.fast.app.debug.SamplePicker
import dev.deepu.fast.app.details.*
import dev.deepu.fast.app.glass.WindowGlassHost
import dev.deepu.fast.app.labs.*
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.pair.*
import dev.deepu.fast.app.picker.*
import dev.deepu.fast.app.pulls.*
import dev.deepu.fast.app.sidechat.SecretRequestSheet
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.thread.ThreadChrome
import dev.deepu.fast.app.thread.ThreadHeaderBar
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.*
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.cloud.CloudAccountEngine
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.projects.AdminMachine
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.MutableStateFlow
import dev.deepu.fast.core.sidechat.SecretRequest
import dev.deepu.fast.core.sidechat.SecretStatus
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class Beta6AcceptanceTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val rig = AppRig(compose)
  private val scope = MainScope()
  private val http = FakeCloudTransport()
  private val keys = object : SealingKeys {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    override fun existing() = key
    override fun create() = key
    override fun discard() = error("Unexpected key loss")
  }
  private val file get() = File(compose.activity.cacheDir, "clerk-test.bin")
  private val checkpoint = CredentialRef("connect.clerk.pending")
  private fun vault() = SealedSecretVault(file, KeystoreSealer(keys)) { throw it }
  private fun controller(): ConnectController {
    val display = ConnectDisplayHttp(http)
    val storage = vault()
    val engine = CloudAccountEngine(display, storage, SealedProofKeys(storage), { http.now }, { "test" }, "test")
    val process = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    return ConnectController(process, engine, display, { emptyList() }, {}, {}, { http.now })
  }

  @After fun close() { scope.cancel() }

  private fun act(controller: ConnectController, action: ConnectController.() -> Unit) {
    compose.runOnIdle { controller.action() }
    compose.waitUntil(15000) { compose.runOnIdle { !controller.busy } }
    assertNull(controller.error)
  }

  private fun closeProcess(controller: ConnectController) {
    val closing = scope.launch { controller.close() }
    compose.waitUntil(15000) { compose.runOnIdle { closing.isCompleted } }
    assertFalse(closing.isCancelled)
  }

  private fun pending(): ConnectController {
    val login = controller()
    act(login) { restore() }
    act(login) { begin("alex@example.org") }
    act(login) { select(Factor.Email) }
    assertEquals(Factor.Email, login.login?.factor)
    assertFalse(file.readText().contains("alex@example.org"))
    assertNotNull(runBlocking { vault().read(checkpoint) })
    return login
  }

  @Test fun backgroundAndFreshProcessKeepThePreparedEmailCodeUntilSuccess() {
    var active by mutableStateOf<ConnectController?>(null)
    compose.setContent { FastThemeProvider { active?.let { ConnectScreen(it) {} } } }
    val login = pending()
    compose.runOnIdle { active = login }
    rig.waitFor("Resend code")
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    compose.onNodeWithText("Resend code").assertExists()
    compose.runOnIdle { active = null }
    closeProcess(login)
    val fresh = controller()
    val calls = http.calls.size
    act(fresh) { start { emptyMap() } }
    compose.runOnIdle { active = fresh }
    compose.onNodeWithText("Resend code").assertExists()
    assertTrue(fresh.resumedChallenge)
    assertEquals("alex@example.org", fresh.login?.email)
    assertEquals(Factor.Email, fresh.login?.factor)
    assertTrue(http.calls.drop(calls).single().url.substringBefore('?').endsWith("/client"))
    act(fresh) { verify("001234") }
    assertNotNull(fresh.signedInAs)
    assertNull(runBlocking { vault().read(checkpoint) })
  }

  @Test fun cancelAndExpiryRemoveTheCheckpointOnDisk() {
    compose.setContent { Box(Modifier.fillMaxSize()) }
    val login = pending()
    act(login) { dismissLogin() }
    assertNull(runBlocking { vault().read(checkpoint) })
    val next = pending()
    closeProcess(next)
    http.now += 600_000L
    val expired = controller()
    act(expired) { restore() }
    assertNull(expired.login)
    assertNull(runBlocking { vault().read(checkpoint) })
  }

  @Test fun pairingAndLoginAllowCaptureWhileSecretsSecureTheWindowUntilDismissal() {
    rig.pair()
    val form = controller()
    val pairings = Pairings(rig.core, scope)
    val request = SecretRequest(ThreadId("thread"), ItemId("item"), "Access token", "Build", SecretStatus.Pending, Visibility.Local)
    var page by mutableIntStateOf(0)
    fun secure() = compose.runOnIdle { compose.activity.window.attributes.flags and FLAG_SECURE != 0 }
    compose.setContent {
      FastThemeProvider {
        WindowGlassHost(false, Modifier) {
          when (page) {
            0 -> PairScreen(pairings, emptyList(), { null }, null)
            1 -> ConnectScreen(form) {}
            2 -> SecretRequestSheet(EnvironmentId("host"), request, { _, _ -> }) {}
          }
        }
      }
    }
    assertFalse(secure())
    act(form) { restore() }
    compose.runOnIdle { page = 1 }
    compose.onNodeWithText("Sign in").performClick()
    compose.onNodeWithText("Email address").assertExists()
    assertFalse(secure())
    compose.runOnIdle { page = 2 }
    compose.onNodeWithContentDescription("Access token").assertExists()
    assertTrue(secure())
    compose.runOnIdle { page = 3 }
    assertFalse(secure())
  }

  @Test fun partialPullsShowOneMutedRowAndOnlyConfirmedChanges() {
    fun reply(text: String) = Reply.Success(Json.parseToJsonElement(text))
    fun entry(number: Int) = """{"host":"github.com","projectId":"p","repository":"garden/mobile","number":$number,
      "title":"Search $number","state":"open","url":"https://github.com/garden/mobile/pull/$number",
      "headBranch":"search","baseBranch":"main","additions":0,"deletions":0}"""
    rig.host.onCall("pullRequests.list") {
      reply("""{"entries":[${entry(12)},${entry(13)}],"viewers":{},"errors":[],"truncated":false,"nextCursors":{},
        "providers":[{"host":"github.com","configured":true},{"host":"other.example","configured":false}]}""")
    }
    rig.host.onCall("pullRequests.listStats") {
      reply("""{"stats":[{"host":"github.com","projectId":"p","repository":"garden/mobile","number":12,"additions":43,"deletions":7}]}""")
    }
    rig.pair()
    compose.setContent {
      FastThemeProvider {
        FastSheetHost { PullsScreen(rememberPullsStore(rig.core, null), rig.core.environments.value) { _, _ -> } }
      }
    }
    rig.waitFor("+43")
    compose.onNodeWithText("−7").assertIsDisplayed()
    compose.onNodeWithText("#13").assertIsDisplayed()
    compose.onNodeWithText("1 source unavailable").assertHeightIsEqualTo(44.dp)
    for (label in listOf("Retry", "+0", "−0", "Pull requests unavailable")) compose.onNodeWithText(label).assertDoesNotExist()
    compose.onNodeWithContentDescription("Retry unavailable sources").assertDoesNotExist()
  }

  @Test fun chatsOpenOnlyFullDraftPagesIncludingBothLegacyRoutes() {
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithText("Recent").assertDoesNotExist()
    compose.onNodeWithContentDescription("New thread").performClick()
    rig.waitFor("What should we build")
    compose.onNodeWithContentDescription("Choose project").assertExists()
    compose.onNodeWithContentDescription("Open the whole page").assertDoesNotExist()
    val page = Route.NewThread("route", "draft")
    for (flag in listOf("true", "false")) assertEquals(page, Route.decode(listOf("new-thread", "route", "draft", flag)))
  }

  @Test fun compactPickerReusesOnePanelForEveryDescriptorAndBack() {
    compose.setContent { FastThemeProvider { SamplePicker(false, threeModels = true) } }
    val node = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL))
    val panel = node.fetchSemanticsNode()
    assertTrue(panel.boundsInRoot.height / compose.density.density <= 300f)
    for (name in listOf("Opus 5.5", "GPT-6.3 Astra", "Composer 2")) compose.onNodeWithText(name).assertIsDisplayed()
    val sliders = compose.onNodeWithContentDescription(PickerWords.OPTIONS)
    val footer = listOf(compose.onNodeWithText("Effort"), compose.onNodeWithText("Permissions"), sliders)
    val tops = footer.map { it.assertHeightIsEqualTo(48.dp).fetchSemanticsNode().boundsInRoot.top }
    assertEquals(1, tops.distinct().size)
    sliders.performClick()
    assertEquals(panel.id, node.fetchSemanticsNode().id)
    for (name in listOf("Effort", "Permissions", "Fast mode", "Ultracode", "Extended context"))
      compose.onNodeWithText(name).assertIsDisplayed()
    compose.onNodeWithText("Models").performClick()
    compose.onNodeWithContentDescription("Favorites").assertIsSelected()
    assertEquals(panel.id, node.fetchSemanticsNode().id)
  }

  @Test @Config(qualifiers = "w320dp-h460dp-xhdpi")
  fun twoRealAttachmentsFoldUnderPressureAndReturnOnDismiss() {
    val ref = rig.pair()
    val handle = rig.core.thread(ref)
    rig.waitForCore { handle.model.value.status == ThreadStatus.Current }
    val images = HeldImages(List(2) { LocalImage("id-$it", "Photo $it", "image/png", 16, 2, 2, "", "") }, 0)
    val field = TextFieldState("Draft")
    compose.setContent {
      FastThemeProvider {
        val model by handle.model.collectAsState()
        ThreadChrome(top = {}, bottom = {
          Composer(field, remember { mutableIntStateOf(0) }, model.composer, model.composer.offer, {},
            images = images, liveModel = rememberLiveModelControl(rig.core, handle))
        }, content = { _, _ -> })
      }
    }
    fun photos(size: Int) {
      repeat(2) { compose.onNodeWithContentDescription("Photo $it").assertWidthIsEqualTo(size.dp) }
    }
    photos(96)
    compose.onNode(hasContentDescription("Model,", substring = true)).performClick()
    compose.onNodeWithContentDescription("2 attachments").assertIsDisplayed()
    compose.onNodeWithContentDescription("Photo 0").assertWidthIsEqualTo(32.dp)
    compose.onNodeWithContentDescription("Photo 1").assertDoesNotExist()
    compose.onNodeWithContentDescription(PickerWords.CLOSE).performClick()
    photos(96)
    compose.onNodeWithTag(TEXT_BOX).assert(hasText("Draft"))
    handle.close()
  }

  @Test fun labsFirstCompositionUsesHostFactsBeforeTheAdminConnectionArrives() {
    val env = rig.pair().environmentId
    rig.waitForCore { rig.core.facts.value[env] != null }
    val facts = rig.core.facts.value.getValue(env).copy(threadGroupsEnabled = true, backgroundCompactionEnabled = false)
    val core = object : T3Core by rig.core {
      override val facts = MutableStateFlow(mapOf(env to facts))
    }
    val host = LabsHost(AdminMachine(Owner(env, 1), "Laptop", true, true, true), emptyMap())
    val frames = mutableListOf<LabsHost>()
    compose.setContent {
      FastThemeProvider {
        val hosts = connectedExperiments(core, listOf(host))
        SideEffect { frames.add(hosts.single()) }
        LabsScreen(hosts) {}
      }
    }
    compose.onNodeWithText("Thread groups").assertIsDisplayed()
    val initial = frames.first()
    assertEquals(true, initial.settings[HostExperiment.ThreadGroups]?.checked)
    assertEquals(false, initial.settings[HostExperiment.BackgroundCompaction]?.checked)
    assertNull(initial.settings[HostExperiment.ThreadGroups]?.onChange)
    assertNull(initial.notice)
    compose.onNode(hasText("Loading settings", substring = true)).assertDoesNotExist()
    compose.onNodeWithText("Quick compose", ignoreCase = true).assertDoesNotExist()
  }

  @Test fun firstTapStartsAtZeroAndDragRevealsExactlyTheDistancePastSlop() {
    lateinit var motion: DetailsMotion
    var slop = 0f
    compose.setContent {
      FastThemeProvider {
        val scope = rememberCoroutineScope()
        motion = remember { DetailsMotion(scope, 1400f, false) {} }
        slop = LocalViewConfiguration.current.touchSlop
        Box(Modifier.fillMaxSize()) {
          ThreadHeaderBar("Details", null, motion.progress, false, {}, { motion.settle(true) }, {}, pull = motion.pull {})
          if (motion.mounted) DetailsFrame(motion.progress, {}, {
            Box(Modifier.fillMaxWidth().height(16.dp).testTag("edge"))
          }, anchorBottom = 54.dp, motion = motion) { Spacer(Modifier.height(480.dp)) }
        }
      }
    }
    val clock = compose.mainClock
    clock.autoAdvance = false
    val title = compose.onNodeWithContentDescription("Open thread details for Details")
    title.performClick()
    fun progress() = compose.runOnIdle { motion.progress() }
    clock.advanceTimeByFrame()
    assertEquals(0f, progress(), 0f)
    val samples = List(16) { clock.advanceTimeByFrame(); progress() }
    assertTrue(samples.zipWithNext().all { (a, b) -> b >= a })
    assertTrue(samples.filter { it > 0f && it < 1f }.distinct().size >= 5)
    assertEquals(1f, samples.last(), 0f)
    compose.runOnIdle { motion.settle(false) }
    clock.advanceTimeBy(240)
    title.performTouchInput {
      down(center)
      moveBy(Offset(0f, slop + 1.dp.toPx()))
      moveBy(Offset(0f, 63.dp.toPx()))
    }
    clock.advanceTimeByFrame()
    clock.advanceTimeByFrame()
    val edge = compose.onNodeWithTag("edge").fetchSemanticsNode().boundsInRoot.bottom
    assertEquals(64f, edge / compose.density.density + 9f - 60f, 2f)
    title.performTouchInput { cancel() }
    clock.autoAdvance = true
  }

  @Test fun statusGuardEndsAtTheInsetLeavingHeaderAndComposerBackdropsLive() {
    var canvas = 0
    compose.setContent {
      FastThemeProvider {
        canvas = Fast.colors.screen.toArgb()
        ThreadChrome(top = { Spacer(Modifier.height(90.dp)) }, bottom = { Spacer(Modifier.height(68.dp)) },
          content = { _, _ -> Box(Modifier.fillMaxSize().background(Color.Magenta)) })
      }
    }
    for (height in listOf(62, 33, 0)) {
      compose.runOnIdle {
        val status = WindowInsetsCompat.Type.statusBars()
        val insets = WindowInsetsCompat.Builder().setInsets(status, Insets.of(0, height, 0, 0)).setVisible(status, height > 0).build()
        ViewCompat.dispatchApplyWindowInsets(compose.activity.findViewById<android.view.View>(android.R.id.content), insets)
      }
      val image = compose.runOnIdle {
        val view = compose.activity.findViewById<android.view.View>(android.R.id.content)
        createBitmap(view.width, view.height).also { view.draw(Canvas(it)) }
      }
      for (y in 0 until height) assertEquals(canvas, image.getPixel(image.width / 2, y))
      for (y in listOf(height, height + 44, image.height - 44)) assertEquals(Color.Magenta.toArgb(), image.getPixel(image.width / 2, y))
    }
  }

  @Test fun providerSwitchRunsAtEverySimulated120HzFrameWithoutRecomposingTheRows() {
    val clock = BroadcastFrameClock()
    val motion = ProviderMotion(CoroutineScope(scope.coroutineContext + Dispatchers.Unconfined + clock), 3, 0)
    val pages = mutableMapOf<String?, Int>()
    compose.setContent {
      ProviderPages(listOf(null, "codex", "claude", "cursor"), motion, false,
        androidx.compose.runtime.saveable.rememberSaveableStateHolder(), Modifier.fillMaxWidth()) { provider ->
        SideEffect { pages[provider] = (pages[provider] ?: 0) + 1 }
        Spacer(Modifier.fillMaxWidth().height(48.dp))
      }
    }
    compose.runOnIdle { motion.select(3) }
    val start = compose.runOnIdle { pages.toMap() }
    assertEquals(setOf(null, "cursor"), start.keys)
    val positions = List(18) { frame ->
      compose.runOnIdle {
        clock.sendFrame((frame + 1L) * 1_000_000_000L / 120)
        motion.position
      }
    }
    assertEquals(0f, positions.first(), 0f)
    assertTrue(positions.zipWithNext().all { (a, b) -> b > a })
    assertEquals(3f, positions.last(), 0f)
    assertEquals(start, compose.runOnIdle { pages.toMap() })
    assertEquals(-1, motion.neighbor)
  }

  @Test fun productionPreviewsRenderPopulatedScreensInBothThemes() {
    rig.pair()
    val previews = mapOf(
      "b6_picker_compact" to hasText("Opus 5.5"),
      "b6_picker_sliders" to hasText("Extended context"),
      "b6_picker_with_images" to hasContentDescription("2 attachments"),
      "b6_pulls_partial" to hasText("1 source unavailable"),
      "b6_thread_status_guard" to hasContentDescription("Open thread details for Long thread: sync audit"),
      "b6_labs_instant" to hasText("Thread groups"),
    )
    var state by mutableStateOf(previews.keys.first())
    var dark by mutableStateOf(false)
    compose.setContent {
      key(state, dark) {
        if (state.startsWith("b6_picker") || state == "b6_thread_status_guard")
          dev.deepu.fast.app.debug.LivePreview(state, dark, true, {}, rig.core)
        else dev.deepu.fast.app.debug.ParityScreen(state, dark, true) {}
      }
    }
    for (night in listOf(false, true)) for ((name, matcher) in previews) {
      compose.runOnIdle { dark = night; state = name }
      rig.waitFor { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
      compose.onNode(matcher).assertIsDisplayed()
      if (name == "b6_picker_with_images") compose.onNodeWithText("Opus 5.5").assertIsDisplayed()
      if (name == "b6_pulls_partial") compose.onNodeWithText("+158").assertIsDisplayed()
      if (name == "b6_labs_instant") compose.onNodeWithText("Quick compose", ignoreCase = true).assertDoesNotExist()
      val shotsDir = System.getenv("SHOTS")
      if (shotsDir != null) {
        compose.runOnIdle {
          val view = compose.activity.findViewById<android.view.View>(android.R.id.content)
          val image = createBitmap(view.width, view.height)
          view.draw(Canvas(image))
          val mode = if (night) "dark" else "light"
          File(shotsDir, "$name-$mode.png").outputStream().use {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
          }
          image.recycle()
        }
      }
    }
  }

  @Test fun startupAndPickerKeepExpensiveWorkOffTheInteractionPath() {
    fun source(name: String) = File("src/main/kotlin/dev/deepu/fast/app/$name.kt").readText()
    val startup = source("FastApp")
    val warm = startup.substringBefore("GlassLens.prewarm()")
    assertTrue(warm.length < startup.length && "firstFrame.await()" in warm.substringAfterLast("io.launch"))
    assertTrue("RuntimeShader(PanelShader)" in source("glass/GlassLens"))
    for (name in listOf("picker/ModelPicker", "picker/ProviderPages", "picker/PickerOptions", "glass/GlassSurface")) {
      val code = source(name)
      assertFalse(name, "animateContentSize" in code || "SubcomposeLayout" in code)
    }
    for (name in listOf("pair/PairScreen", "cloud/ConnectScreen", "cloud/ConnectSignInSheet")) {
      val code = source(name)
      assertFalse(name, "HiddenFromRecents" in code || "FLAG_SECURE" in code)
    }
  }
}
