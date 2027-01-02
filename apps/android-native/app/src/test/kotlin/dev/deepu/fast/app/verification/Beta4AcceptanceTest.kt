package dev.deepu.fast.app.verification

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.graphics.createBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.*
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.inbox.inboxItems
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocketFactory
import kotlinx.serialization.json.*
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.newthread.NewThreadScreen
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.picker.*
import dev.deepu.fast.app.settings.HostScreen
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.persist.*
import dev.deepu.fast.core.picker.RunSettings
import dev.deepu.fast.core.picker.providersIn
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val narrow = "w360dp-h780dp-xhdpi"
private const val large = "w412dp-h915dp-xhdpi"

private fun SemanticsNode.screenBounds(): Rect {
  val location = IntArray(2)
  (root as ViewRootForTest).view.getLocationOnScreen(location)
  return boundsInRoot.translate(location[0].toFloat(), location[1].toFloat())
}

private fun SemanticsNode.pairing(): Boolean =
  config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Pair a host" || it.text == "Connect a computer" } ||
    children.any { it.pairing() }

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = narrow)
class Beta4AcceptanceTest {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val rig = AppRig(compose)
  private val density get() = compose.density.density
  private fun nodes(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes()
  private fun hasTopLeftBack() = nodes(hasContentDescription("Back") and hasClickAction()).any {
    val rect = it.boundsInRoot
    !rect.isEmpty && rect.center.x <= 56 * density && rect.center.y <= 88 * density
  }

  @Test fun noPairingFramesDuringConnectOnlyRestart() {
    val dir = File(compose.activity.filesDir, "reopen").apply { mkdirs() }
    val vault = InMemoryVault()
    val scope = coreScope()
    val observer = compose.activity.window.decorView.viewTreeObserver
    var frames = 0
    var pairing = 0
    var root: RootForTest? = null
    val probe = ViewTreeObserver.OnPreDrawListener {
      root?.semanticsOwner?.unmergedRootSemanticsNode?.let {
        frames++
        if (it.pairing()) pairing++
      }
      true
    }
    try {
      val paths = StoragePaths(File(dir, "user.db").path, File(dir, "cache.db").path)
      runBlocking(Dispatchers.IO) {
        val storage = Storage.open(AndroidSQLiteDriver(), paths, { File(it).delete() }, vault,
          StorageDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.IO), scope, { "connect.saved" })
        storage.register(EnvironmentId("desk"), "Desk", "https://host.example", "{}", "unused", 1)
        storage.close()
      }
      val core = T3Core(corePlatform(dir, vault, rig.host, rig.host, scope, { "test" }))
      core.startInFront()
      val pairings = Pairings(core, scope)
      val shares = Shares(core, { null }, scope)
      val launches = MutableStateFlow(LaunchRequest(1))
      observer.addOnPreDrawListener(probe)
      compose.setContent {
        root = LocalView.current as RootForTest
        FastThemeProvider { FastAppRoot(core, pairings, shares, remember { mutableIntStateOf(0) }, launches) }
      }
      compose.waitForIdle()

      assertTrue(frames > 0)
      assertEquals(0, pairing, "Pair visible on $pairing of $frames sampled pre-draws")
      compose.onNodeWithText("Chats").assertIsDisplayed()
    } finally {
      observer.removeOnPreDrawListener(probe)
      scope.cancel()
    }
  }

  @Test fun sixMessageQuestionsFromFiveCompletedRemoteThreadsAreExcluded() {
    val scope = coreScope()
    val ids = rig.world.threadIds.takeLast(5)
    val live = rig.world.threadIds.first()
    val counts = ids.associateWith { if (it == ids.first()) 2 else 1 } + (live to 1)
    for ((id, count) in counts) {
      rig.world.askQuestions(id, List(count) { "$id-$it" to "Question $it" }, blocks = false)
    }
    fun rewrite(value: JsonElement): JsonElement = when (value) {
      is JsonArray -> JsonArray(value.map(::rewrite))
      is JsonObject -> {
        val id = value["id"]?.jsonPrimitive?.content
        when {
          "pendingRuntimeRequest" in value && id in ids -> JsonObject(value + mapOf(
            "creationSource" to JsonPrimitive("mcp"),
            "delegatedFrom" to buildJsonObject { put("environmentId", "remote"); put("threadId", "parent") },
            "status" to JsonPrimitive("completed"),
            "latestRunCompletedAt" to JsonPrimitive("2026-12-09T01:00:00Z"),
            "pendingRuntimeRequest" to JsonObject(value.getValue("pendingRuntimeRequest").jsonObject +
              ("createdAt" to JsonPrimitive("2026-12-08T23:00:00Z"))),
          ))
          "pendingRuntimeRequest" in value && id == live -> JsonObject(value + mapOf(
            "status" to JsonPrimitive("running"), "activityRunStatus" to JsonPrimitive("running"),
            "latestRunCompletedAt" to JsonNull, "activeRunId" to value.getValue("latestRunId"),
          ))
          else -> JsonObject(value.mapValues { rewrite(it.value) })
        }
      }
      else -> value
    }
    rig.host.splitsFrames = false
    val sockets = WireSocketFactory { url, headers, listener ->
      rig.host.open(url, headers, object : WireListener by listener {
        override fun onMessage(text: String) {
          listener.onMessage(if ("pendingRuntimeRequest" in text) rewrite(Json.parseToJsonElement(text)).toString() else text)
        }
      })
    }
    try {
      val core = T3Core(corePlatform(File(compose.activity.filesDir, "waves"), InMemoryVault(), sockets, rig.host, scope, { "test" }))
      core.startInFront()
      core.pairNow(rig.world)
      rig.waitForCore { core.threads.value.rows.any { it.ref.threadId.value == live } }
      val rows = core.threads.value.rows
      val env = rows.first().ref.environmentId
      val shell = checkNotNull(core.shell(env)?.value?.state)
      for (id in ids) {
        val thread = checkNotNull(shell.threads[id])
        assertEquals("remote", thread.delegatedFrom?.environmentId?.value)
        assertEquals(dev.deepu.fast.core.domain.RunStatus.Completed, thread.status)
        assertEquals(false, thread.pendingRequest?.blocking)
      }
      assertEquals(listOf(live), rows.map { it.ref.threadId.value })
      val handles = counts.keys.associate { id ->
        val ref = ThreadRef(env, ThreadId(id))
        ref to core.thread(ref)
      }
      try {
        rig.waitForCore { handles.all { (ref, handle) -> handle.model.value.requests.size == counts[ref.threadId.value] } }
        val cards = handles.mapValues { it.value.model.value.requests }
        assertEquals(6, cards.filterKeys { it.threadId.value in ids }.values.sumOf { it.size })
        val items = inboxItems(core.threads.value.attention, setOf(env), cards)
        assertEquals(0, items.badge)
        assertEquals(listOf(live), items.asked.map { it.row.ref.threadId.value }, "Asked while working")
      } finally {
        handles.values.forEach { it.close() }
      }
    } finally {
      scope.cancel()
    }
  }

  @Test fun searchHidesDockUntilKeyboardDismissal() {
    rig.pair()
    rig.show()
    rig.waitFor("Fix scroll jump")
    val dock = hasContentDescription("New thread") or hasContentDescription("Settings")
    compose.onNodeWithContentDescription("New thread").assertIsDisplayed()
    compose.onNodeWithContentDescription("Search chats").performClick()
    compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("Fix")
    fun keyboard(dp: Int) = compose.runOnIdle {
      val ime = WindowInsetsCompat.Type.ime()
      val insets = WindowInsetsCompat.Builder().setInsets(ime, Insets.of(0, 0, 0, (dp * density).toInt()))
        .setVisible(ime, dp > 0).build()
      ViewCompat.dispatchApplyWindowInsets(compose.activity.findViewById<View>(android.R.id.content), insets)
    }
    keyboard(300)
    val visible = nodes(dock).map { it.boundsInWindow }.filterNot { it.isEmpty }
    keyboard(0)
    compose.onNodeWithContentDescription("Close search").performClick()
    compose.onNodeWithContentDescription("New thread").assertIsDisplayed()
    assertTrue(visible.isEmpty(), "Dock still visible with 300dp IME: $visible")
  }

  @Test fun usageBackReturnsStraightToThread() {
    val title = "Fix scroll jump"
    rig.pair(title)
    rig.show()
    rig.waitFor(title)
    compose.onNodeWithText(title).performClick()
    rig.waitFor { nodes(hasTestTag(TEXT_BOX)).isNotEmpty() }
    compose.onNodeWithText(title).performClick()
    rig.waitFor("Usage")
    compose.onNodeWithText("Usage").performScrollTo().performClick()
    compose.onNodeWithContentDescription("Filter computers").assertIsDisplayed()
    val pill = nodes(hasText("Back to thread")).map { it.boundsInWindow }
    val header = SemanticsMatcher("Usage header") { it.boundsInRoot.height <= 100 * density } and
      hasAnyDescendant(hasContentDescription("Filter computers"))
    val back = hasTopLeftBack() && nodes(hasContentDescription("Back") and hasAnyAncestor(header)).isNotEmpty()
    if (back) compose.onNodeWithContentDescription("Back").performTouchInput { click() }
    else compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    val details = nodes(hasContentDescription("Close details")).isNotEmpty()
    assertTrue(back && pill.isEmpty() && !details, "top-left Back=$back, bottom pill=$pill, returned to details=$details")
    compose.onNodeWithTag(TEXT_BOX).assertIsDisplayed()
  }

  @Test fun hostNameUsesGroupedSettingsChrome() {
    val id = rig.pair().environmentId
    compose.setContent { FastThemeProvider { HostScreen(rig.core, id, {}, {}, {}) } }
    val raw = nodes(hasText("Save name")).map { it.boundsInWindow }
    val source = File("src/main/kotlin/dev/deepu/fast/app/settings/HostScreen.kt").readText()
    val nameBlock = source.substringAfter("fun NameBlock(").substringBefore("@Composable")
    val grouped = listOf("SettingsCard", "SettingsGroupCard").any { it in nameBlock }
    val back = hasTopLeftBack()
    assertTrue(back && grouped && raw.isEmpty(), "top-left Back=$back, grouped name=$grouped, raw Save name=$raw")
  }

  @Test fun quickTapCannotBrightenAfterRelease() {
    compose.setContent {
      FastThemeProvider(dark = true) {
        Box(Modifier.size(64.dp).background(Color.Black).testTag("tap").fastClickable(FastPressFeedback.Row) {})
      }
    }
    val button = compose.onNodeWithTag("tap")
    val point = button.fetchSemanticsNode().boundsInWindow.center
    val view = compose.activity.window.decorView
    val image = createBitmap(view.width, view.height)
    fun ink() = compose.runOnIdle {
      view.draw(Canvas(image))
      android.graphics.Color.red(image.getPixel(point.x.toInt(), point.y.toInt()))
    }
    compose.mainClock.autoAdvance = false
    try {
      button.performTouchInput { down(center) }
      val pressed = ink()
      button.performTouchInput { up() }
      val samples = listOf(pressed, ink()) + List(10) { compose.mainClock.advanceTimeByFrame(); ink() }
      assertTrue(pressed > 0, "Press was never drawn")
      assertTrue(samples.zipWithNext().all { (a, b) -> b <= a }, "Quick-tap ink levels $samples")
    } finally {
      compose.mainClock.autoAdvance = true
      image.recycle()
    }
  }

  private fun showOptions(disabled: Boolean = false) {
    fun option(id: String, label: String, vararg choices: String) = OptionDescriptor(id, label, OptionType.Select, null, null,
      choices.mapIndexed { i, value -> OptionChoice(value.lowercase(), value, i == 0) })
    val descriptors = listOf(option("reasoningEffort", "Reasoning", "Low", "Medium", "High"),
      option("serviceTier", "Service tier", "Standard", "Fast"), option("cyber", "Cyber Access", "Off", "On"))
    val models = List(12) { ModelFacts("m$it", "Model $it", null, null, it == 0, false, false, descriptors = descriptors) }
    val provider = ProviderFacts("codex", "codex", "Codex", true, true, null, emptyList(), true, models)
    val off = listOf("Claude 1", "Claude 2", "Cursor", "Grok").map {
      provider.copy(instanceId = it, driver = it.substringBefore(" ").lowercase(), label = it, enabled = false,
        models = listOf(models.first().copy(label = "Hidden $it")))
    }
    val facts = HostFacts(EnvironmentId("desk"), "Desk", "1", listOf(provider) + if (disabled) off else emptyList(),
      LaunchDefaults(null, null, null, null), emptyMap(), null, null, emptyList(), emptyList(),
      HostAbilities(false, false, false, false, false, false), null, null, true)
    compose.setContent {
      FastThemeProvider {
        PickerBody(facts.providersIn(null), off.map { ModelFavorite(it.instanceId, "m0") }.toSet(),
          RunSettings(ModelPick("codex", "m0"), RuntimeMode.FullAccess),
          listOf(RuntimeMode.FullAccess, RuntimeMode.ApprovalRequired), null, true, {}, { _, _ -> }, {}, {})
      }
    }
  }

  @Test fun disabledProvidersAbsentFromTabsFavoritesAndSearch() {
    showOptions(disabled = true)
    compose.onNodeWithText("Model 0").assertIsDisplayed()
    val tabs = listOf("Claude 1", "Claude 2", "Cursor", "Grok").filter { nodes(hasContentDescription(it, substring = true)).isNotEmpty() }
    compose.onNodeWithContentDescription("Favorites").performClick()
    val favorites = nodes(hasText("Hidden", substring = true)).size
    compose.onNodeWithContentDescription("Search models").performClick().performTextInput("Hidden")
    val search = nodes(hasText("Hidden ", substring = true) and hasClickAction()).size
    assertTrue(tabs.isEmpty() && favorites == 0 && search == 0, "Disabled tabs=$tabs, favorites=$favorites, search=$search")
  }

  @Test fun fourOptionsLeaveFiveCompleteRows() {
    showOptions()
    val rows = nodes(hasText("Model ", substring = true) and hasClickAction())
    assertTrue(rows.isNotEmpty())
    val visible = rows.count { it.boundsInRoot.height >= it.size.height - 1 }
    assertTrue(visible >= 5, "Only $visible fully visible models with four options")
  }

  @Test fun reasoningDoesNotCoverNeighbors() = checkSelector("Reasoning", "High")
  @Test fun permissionsDoNotCoverSlider() = checkSelector("Permissions", PickerWords.access(RuntimeMode.ApprovalRequired))
  @Test fun serviceTierDoesNotCoverNeighbors() = checkSelector("Service tier", "Fast")
  @Test fun cyberDoesNotCoverNeighbors() = checkSelector("Cyber Access", "On")

  private fun checkSelector(label: String, choice: String) {
    showOptions()
    compose.onNodeWithContentDescription(PickerWords.OPTIONS).performClick()
    val selector = compose.onNodeWithText(label).performScrollTo()
    val other = listOf("Reasoning", "Permissions", "Service tier", "Cyber Access").filterNot { it == label }
    val slider = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
    val protected = (nodes(slider) + other.flatMap { nodes(hasText(it)) }).map { it.screenBounds() }.filterNot { it.isEmpty }
    selector.performClick()
    val selected = compose.onNodeWithText(choice).assertIsDisplayed().fetchSemanticsNode()
    assertTrue(protected.isNotEmpty())
    val menu = generateSequence(selected) { it.parent }.first { SemanticsActions.ScrollBy in it.config }.screenBounds()
    assertTrue(protected.none { it.overlaps(menu) }, "$label choice $menu overlaps ${protected.filter { it.overlaps(menu) }}")
  }

  @Test fun narrowDrafts() = drafts(1f)
  @Test fun narrowLargeTextDrafts() = drafts(1.3f)
  @Test @Config(qualifiers = large) fun flagshipDrafts() = drafts(1f)
  @Test @Config(qualifiers = large) fun flagshipLargeTextDrafts() = drafts(1.3f)

  private fun drafts(scale: Float) {
    rig.pair()
    rig.waitForCore { rig.core.facts.value.values.any { it.live } }
    val handle = rig.core.newThread()
    val core = object : T3Core by rig.core {
      override fun newThread(draft: String?): NewThreadHandle = handle
    }
    val route = Route.NewThread("test", handle.draft)
    compose.setContent {
      CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
        FastThemeProvider { NewThreadScreen(core, route, { false }, null, {}, {}) }
      }
    }
    val model = hasContentDescription("Model,", substring = true)
    val picker = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL)
    val gaps = linkedMapOf<String, Float>()
    fun measure(state: String) {
      rig.waitFor { nodes(model and isEnabled()).isNotEmpty() }
      val plus = compose.onNodeWithContentDescription("Add or change options").fetchSemanticsNode()
      val composer = checkNotNull(plus.layoutInfo.parentInfo?.parentInfo?.coordinates)
      compose.onNode(model).performClick()
      rig.waitFor { nodes(picker).isNotEmpty() }
      val panel = compose.onNode(picker).fetchSemanticsNode().layoutInfo.coordinates
      gaps[state] = compose.runOnIdle {
        val draft = composer.boundsInWindow()
        val sheet = panel.boundsInWindow()
        assertFalse(draft.isEmpty || sheet.isEmpty, "Unmeasured $state composer or picker")
        (draft.top - sheet.bottom) / density
      }
      compose.onNodeWithContentDescription("Close model picker").performClick()
      rig.waitFor { nodes(picker).isEmpty() }
    }
    measure("empty")
    val paragraph = "First line\nSecond line\nThird line\nFourth line\nFifth line"
    compose.onNode(hasSetTextAction()).performTextInput(paragraph)
    compose.onNode(hasSetTextAction()).assertTextEquals(paragraph)
    measure("five lines")
    val photos = List(3) { index ->
      val file = File(compose.activity.cacheDir, "photo-$index.png")
      val bitmap = createBitmap(16, 16)
      file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      bitmap.recycle()
      ImageSource { PreparedImage(file.path, file.path, file.name, "image/png", file.length(), 16, 16) }
    }
    runBlocking { assertEquals(3, handle.attach(photos).await().added) }
    rig.waitFor { nodes(hasContentDescription("Remove photo-", substring = true)).size == 3 }
    measure("three images")
    assertTrue(gaps.values.all { it in 0f..20f }, "font=$scale composer top minus picker bottom (dp) $gaps")
  }
}
