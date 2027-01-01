package dev.deepu.fast.app.verification

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import dev.deepu.fast.app.*
import dev.deepu.fast.app.home.PairedProjects
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.images.Pictures
import dev.deepu.fast.app.labs.*
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.picker.*
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.FastSheetHost
import dev.deepu.fast.app.ui.FloatingDock
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.app.usage.Metric
import dev.deepu.fast.app.usage.UsageMetrics
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.attach.attachmentLimits
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.picker.RunSettings
import dev.deepu.fast.core.picker.SwitchResult
import dev.deepu.fast.core.projects.AdminMachine
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class Beta5AcceptanceTest : PhoneAcceptance(360)

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h858dp-xhdpi")
class Beta5WideAcceptanceTest : PhoneAcceptance(390)

abstract class PhoneAcceptance(private val width: Int) {
  @get:Rule(order = 0) val compose = createAndroidComposeRule<ComponentActivity>()
  @get:Rule(order = 1) val rig = AppRig(compose)
  private val density get() = compose.density.density
  private val title = "Fix scroll jump"
  private val view get() = compose.activity.window.decorView
  private fun nodes(matcher: SemanticsMatcher, raw: Boolean = false) =
    compose.onAllNodes(matcher, useUnmergedTree = raw).fetchSemanticsNodes()
  private fun button(label: String) = compose.onNodeWithContentDescription(label)
  private fun bounds(label: String) = button(label).fetchSemanticsNode().boundsInWindow
  private fun pixels() = compose.runOnIdle { createBitmap(view.width, view.height).also { view.draw(Canvas(it)) } }
  private fun px(dp: Int) = (dp * density).roundToInt()

  @Before fun enabled() {
    assumeTrue(System.getProperty("fast.verifyBeta5Acceptance") == "true")
    check(view.width == px(width)) { "Expected ${width}dp window, got ${view.width / density}" }
  }

  private fun Any.field(name: String) = generateSequence<Class<*>>(javaClass) { it.superclass }
    .flatMap { it.declaredFields.asSequence() }.single { it.name == name }.apply { isAccessible = true }

  private fun frames(count: Int, start: () -> Unit, sample: (Int) -> Unit) {
    val environment = checkNotNull(compose.field("environment").get(compose))
    val clock = environment.field("frameClock").get(environment) as MonotonicFrameClock
    val delay = clock.field("frameDelayNanos")
    val original = delay.getLong(clock)
    val main = compose.mainClock
    fun interval(frame: Int) = if (frame % 3 == 2) 9L else 8L
    main.autoAdvance = false
    try {
      delay.setLong(clock, 8_000_000)
      if (clock.field("scheduledFrameDispatch").getBoolean(clock)) main.advanceTimeByFrame()
      val origin = main.currentTime
      var delivered = -1L
      val probe = CoroutineScope(Dispatchers.Unconfined).launch {
        repeat(count) { clock.withFrameNanos { delivered = it / 1_000_000 } }
      }
      start()
      repeat(count) { frame ->
        delay.setLong(clock, interval(frame + 1) * 1_000_000)
        main.advanceTimeBy(interval(frame), ignoreFrameDuration = true)
        compose.waitForIdle()
        check(delivered == main.currentTime) { "Expected frame at ${main.currentTime}, received $delivered" }
        sample((delivered - origin).toInt())
      }
      check(probe.isCompleted)
    } finally {
      delay.setLong(clock, original)
      main.autoAdvance = true
    }
  }

  private fun dock() {
    compose.setContent {
      FastThemeProvider(dark = true) {
        Box(Modifier.fillMaxSize().background(Color.Black).padding(top = 80.dp)) {
          FloatingDock(TabLayout.Default, RootTab.Chats, true, 0, {}, {}, {}, {})
        }
      }
    }
    button("Inbox").assertIsDisplayed()
    button("New thread").assertIsDisplayed()
    check(nodes(isSelectable()).size == 5)
  }

  @Test fun selectedDockCapsuleIsHorizontal() {
    dock()
    val tab = bounds("Chats")
    val image = pixels()
    val fill = image.getPixel(tab.center.x.toInt(), tab.top.toInt() + px(9))
    val points = buildList {
      for (x in tab.left.toInt() until tab.right.toInt() + px(6)) {
        for (y in tab.top.toInt() until tab.bottom.toInt()) {
          if (image.getPixel(x, y) == fill) add(Offset(x.toFloat(), y.toFloat()))
        }
      }
    }
    image.recycle()
    val xs = points.groupingBy { it.x }.eachCount().filterValues { it >= px(5) }.keys
    val ys = points.groupingBy { it.y }.eachCount().filterValues { it >= px(5) }.keys
    val w = (xs.max() - xs.min() + 1) / density
    val h = (ys.max() - ys.min() + 1) / density
    assertTrue(w > h && h >= 32, "Selected fill at ${width}dp measures $w × $h dp")
  }

  @Test fun dockAndSideCirclesStayCompact() {
    dock()
    val bar = bounds("Chats").height / density
    val sides = listOf("Inbox", "New thread").map(::bounds)
    val target = chrome("Home", "BottomNav").heightDp!!
    assertTrue(bar <= 52 && sides.all { abs(it.height / density - target) <= 1 && abs(it.width - it.height) <= 1 },
      "Dock ${bar}dp, side buttons ${sides.map { it.height / density }}dp, target ${target}dp")
  }

  @Test fun newThreadStaysStillAcrossDragSlop() {
    dock()
    val add = button("New thread")
    val initial = bounds("New thread").center.y
    val positions = mutableListOf(0f)
    try {
      frames(12, { add.performTouchInput { down(center) } }) {
        add.performTouchInput { moveBy(Offset(0f, -density), 0) }
        positions += (initial - bounds("New thread").center.y) / density
      }
    } finally {
      add.performTouchInput { cancel() }
    }
    assertTrue(positions.all { it == 0f }, "New thread moved during drag: $positions")
  }

  private fun usage() {
    compose.setContent {
      FastThemeProvider(dark = true) {
        Box(Modifier.fillMaxSize().background(Color.Magenta).padding(top = 80.dp)) { UsageMetrics(Metric.Cost) {} }
      }
    }
    for (label in listOf("Cost", "Tokens", "Limits")) compose.onNodeWithText(label).assertIsDisplayed()
  }

  @Test fun usageVisualHeightExcludesTheTouchEnvelope() {
    usage()
    val image = pixels()
    val x = image.width / 2 - px(40)
    val canvas = image.getPixel(x, px(60))
    val painted = (px(70)..px(160)).filter { image.getPixel(x, it) != canvas }
    image.recycle()
    val height = (painted.last() - painted.first() + 1) / density
    assertTrue(height in 36f..42f, "Usage glass measures ${height}dp")
  }

  private fun held(target: SemanticsNodeInteraction, region: Rect, checkText: Boolean = false) {
    val idle = pixels()
    lateinit var pressed: Bitmap
    try {
      frames(24, { target.performTouchInput { down(center) } }) { if (it == 200) pressed = pixels() }
    } finally {
      target.performTouchInput { cancel() }
    }
    val xRange = region.left.toInt() + px(10) until region.right.toInt() - px(10)
    val yRange = region.top.toInt() + px(6) until region.bottom.toInt() - px(6)
    val changed = yRange.sumOf { y -> xRange.count { x -> idle.getPixel(x, y) != pressed.getPixel(x, y) } }
    val inkRange = if (checkText) {
      val label = compose.onNodeWithText("Content", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
      label.left.toInt() - px(6) until label.right.toInt() + px(6)
    } else xRange
    fun ink(image: Bitmap) = inkRange.filter { x -> yRange.any { y -> android.graphics.Color.red(image.getPixel(x, y)) > 110 } }
    val before = ink(idle)
    val after = ink(pressed)
    idle.recycle()
    pressed.recycle()
    val scale = if (checkText) (after.last() - after.first()).toFloat() / (before.last() - before.first()) else 1f
    val ratio = changed.toFloat() / (xRange.count() * yRange.count())
    assertTrue(ratio < .18f && scale >= .98f, "Held control repainted ${ratio * 100}% of inset, ink scale=$scale")
  }

  @Test fun usagePressDoesNotPaintAnotherPill() {
    usage()
    val target = compose.onNodeWithText("Tokens")
    held(target, target.fetchSemanticsNode().boundsInWindow)
  }

  private fun group(check: (SemanticsNodeInteraction, Rect) -> Unit) {
    val hosts = PairedProjects()
    try {
      val core = hosts.start(compose.activity.filesDir, groups = true, groupName = "Content")
      rig.show(core = core, dark = true)
      rig.waitFor("Content")
      val name = compose.onNodeWithText("Content")
      val rect = name.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
      check(name, rect)
    } finally {
      hosts.close()
    }
  }

  @Test fun groupHeadingSitsAboveTheCard() = group { _, heading ->
    val row = compose.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
    val image = pixels()
    val y = heading.center.y.toInt()
    val canvas = image.getPixel(px(3), y)
    val background = image.getPixel(px(156), y)
    val card = image.getPixel(px(156), row.bottom.toInt() - px(6))
    image.recycle()
    assertTrue(heading.bottom <= row.top + 1 && background == canvas && card != canvas,
      "Heading bottom=${heading.bottom / density}, first row=${row.top / density}, heading=$background canvas=$canvas card=$card")
  }

  @Test fun groupHasNoGeneratedInitial() = group { _, rect ->
    val tiles = nodes(hasText("C"), true).filter { it.boundsInWindow.overlaps(rect) }
    assertTrue(tiles.isEmpty(), "Unexpected group initial at ${tiles.map { it.boundsInWindow }}")
  }

  @Test fun groupHeadingDoesNotPaintOrShrinkWhileHeld() = group { target, rect -> held(target, rect, true) }

  private fun thread() {
    rig.pair(title)
    rig.show(dark = true)
    rig.waitFor(title)
    compose.onNodeWithText(title).performClick()
    rig.waitFor { nodes(hasTestTag(TEXT_BOX)).isNotEmpty() && nodes(hasContentDescription("Thread actions")).isNotEmpty() }
  }

  @Test fun modelStaysAgainstSendOnEveryFrame() {
    thread()
    val field = compose.onNodeWithTag(TEXT_BOX)
    field.performTextInput("One")
    val model = hasContentDescription("Model,", substring = true)
    fun gap() = (bounds("Send").left - compose.onNode(model).fetchSemanticsNode().boundsInWindow.right) / density
    val original = gap()
    val samples = linkedMapOf<Int, Float>()
    val lines = "One\nTwo\nThree\nFour\nFive"
    frames(30, { field.performTextReplacement(lines) }) { samples[it] = gap() }
    field.assertTextEquals(lines)
    val bad = samples.filterValues { abs(it - original) > 2 || it !in -1f..12f }
    assertTrue(bad.isEmpty(), "Initial gap ${original}dp, first drifting frame (ms, dp) ${bad.entries.firstOrNull()}, worst ${samples.values.max()}dp")
  }

  @Test fun attachmentMenuHasAllActionsAtEightMilliseconds() {
    val ref = rig.pair(title)
    val config = rig.world.config().toString().replace(""""attachmentUploads":true""",
      """"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":1048576}""")
    rig.host.onCall("server.getConfig") { Reply.Success(Json.parseToJsonElement(config)) }
    val limits = runBlocking { rig.core.attachmentLimits(ref.environmentId) }
    check(limits.images && limits.fileBytes != null)
    val pictures = Pictures(rig.core, null, compose.activity, 1024)
    val launches = MutableStateFlow(LaunchRequest(1, thread = ref))
    compose.setContent {
      val scope = rememberCoroutineScope()
      CompositionLocalProvider(LocalPictures provides pictures) {
        FastAppRoot(rig.core, remember { Pairings(rig.core, scope) }, remember { Shares(rig.core, { pictures }, scope) },
          remember { mutableIntStateOf(0) }, launches)
      }
    }
    rig.waitFor { nodes(hasContentDescription("Attach") and isEnabled()).isNotEmpty() }
    rig.host.faults.delay(400) { frame -> rig.host.requestsFor("server.getConfig").any { it.id == frame.requestId } }
    val actions = listOf("Photos", "Camera", "Files")

    val entry = linkedMapOf<Int, List<String>>()
    frames(6, { button("Attach").performSemanticsAction(SemanticsActions.OnClick) }) { ms ->
      entry[ms] = (actions + listOf("Checking available attachments…", "Cancel")).filter { text -> rig.shows(text) }
    }
    val first = entry.getValue(8)
    rig.waitFor { actions.all { rig.shows(it) } }
    assertTrue(first.containsAll(actions) && entry.values.flatten().none { it.startsWith("Checking") }, "Entry (ms): $entry, settled: $actions")
  }

  private fun working() {
    thread()
    rig.world.work(rig.refOf(title).threadId.value)
    rig.waitFor { nodes(hasContentDescription("Stop run") or hasContentDescription("Stop")).isNotEmpty() }
    rig.waitFor { nodes(hasText("Working", substring = true), true).isNotEmpty() }
  }

  @Test fun activeRunHasOneVisibleStop() {
    working()
    val stops = nodes((hasContentDescription("Stop") or hasContentDescription("Stop run")) and hasClickAction())
      .filterNot { it.boundsInWindow.isEmpty }
    assertTrue(stops.size == 1, "Visible Stop buttons: ${stops.map { it.boundsInWindow }}")
  }

  @Test fun activeRunHasOneLiveTimer() {
    working()
    val timers = nodes(hasText("Working", substring = true), true).filterNot { it.boundsInWindow.isEmpty }
    assertTrue(timers.size == 1 && timers.single().boundsInRoot.top < px(110),
      "Working labels: ${timers.map { it.config[SemanticsProperties.Text] to it.boundsInWindow }}")
  }

  @Test fun titleDetailsShowCpuWithoutMemory() {
    rig.host.onCall("server.getHostResources") {
      Reply.Success(buildJsonObject {
        put("sampledAt", 1234)
        put("cpuUtilization", .375)
        put("cpuCount", 8)
        put("totalMemoryBytes", 24L * 1024 * 1024 * 1024)
        put("availableMemoryBytes", 8L * 1024 * 1024 * 1024)
        put("diskFreeBytes", 50)
        put("diskTotalBytes", 100)
        put("disks", JsonArray(emptyList()))
      })
    }
    thread()
    button("Open thread details for $title").performClick()
    rig.waitFor { rig.shows("CPU", true) }
    val values = nodes(hasText("RAM", substring = true) or hasText("GB", substring = true), true)
    assertTrue(values.isEmpty(), "Thread details expose ${values.map { it.config[SemanticsProperties.Text] }}")
  }

  @Test fun threadMenuOpensAtTopRight() {
    thread()
    val opening = mutableListOf<Rect>()
    frames(32, { button("Thread actions").performSemanticsAction(SemanticsActions.OnClick) }) {
      nodes(hasContentDescription("Copy title")).singleOrNull()?.boundsInWindow?.takeUnless { it.isEmpty }?.let(opening::add)
    }
    rig.waitFor("Rename")
    val row = compose.onNodeWithText("Rename").fetchSemanticsNode()
    val panel = generateSequence(row.layoutInfo) { it.parentInfo }
      .map { it.coordinates.boundsInWindow() }
      .first { it.height > px(140) && it.width >= px(180) && it.height < view.height }
    assertTrue(panel.top < view.height * .35f && panel.right >= view.width * .85f && panel.width < view.width * .97f &&
      opening.firstOrNull()?.let { it.top < view.height * .35f && it.right >= view.width * .85f } == true,
      "Menu origin ${opening.firstOrNull()}, bounds $panel in ${view.width} × ${view.height}")
  }

  private fun search(settings: Boolean) {
    rig.pair()
    rig.show()
    rig.waitFor(title)
    if (settings) button("Settings").performClick()
    val label = if (settings) "Search settings" else "Search chats"
    button(label).performClick()
    compose.onNode(hasSetTextAction()).assertIsDisplayed()
    val close = nodes(hasContentDescription("Close search") and hasClickAction()).singleOrNull()?.boundsInWindow
    val cancel = rig.shows("Cancel")
    val size = px(chrome(if (settings) "Settings" else "Chats", "Close search").heightDp!!)
    assertTrue(!cancel && close != null && abs(close.width - size) <= 1 && abs(close.height - size) <= 1,
      "$label: close=$close, expected ${size}px round X, text Cancel=$cancel")
  }

  @Test fun chatsSearchUsesRoundClose() = search(false)
  @Test fun settingsSearchUsesRoundClose() = search(true)

  @Test fun experimentDescriptionBelongsToTheCard() {
    val experiment = HostExperiment.ThreadGroups
    val machine = AdminMachine(Owner(EnvironmentId("desk"), 1), "Desk", true, true, true)
    val host = LabsHost(machine, mapOf(experiment to HostSetting(true) {}))
    compose.setContent { FastThemeProvider { LabsScreen(listOf(host)) {} } }
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(experiment.detail))
    val toggle = compose.onNodeWithText(machine.label).fetchSemanticsNode()
    val card = checkNotNull(toggle.layoutInfo.parentInfo).coordinates.boundsInWindow()
    val detail = compose.onNodeWithText(experiment.detail, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
    assertTrue(detail.top >= card.top && detail.bottom <= card.bottom, "Thread grouping description $detail outside card $card")
  }

  private val names = listOf("GPT-6.3-Astra", "DeepSeek V4.1 Flash 1214", "Gemini Neon")

  private fun picker() {
    val catalog = rig.world.config()
    val provider = catalog.getValue("providers").jsonArray.first().jsonObject
    val template = provider.getValue("models").jsonArray.first().jsonObject
    val capabilities = Json.parseToJsonElement("""{"optionDescriptors":[
      {"id":"reasoningEffort","label":"Thinking Level","type":"select","currentValue":"high",
        "options":[{"id":"low","label":"Low"},{"id":"high","label":"High"}]},
      {"id":"fastMode","label":"Fast mode","type":"boolean","currentValue":true}
    ]}""")
    val models = JsonArray(List(12) { index ->
      JsonObject(template + mapOf("slug" to JsonPrimitive("model-$index"),
        "name" to JsonPrimitive(names.getOrNull(index) ?: "Other $index"),
        "isDefault" to JsonPrimitive(index == 0), "capabilities" to capabilities))
    })
    val stars = JsonArray(names.indices.map { index ->
      buildJsonObject { put("provider", "codex"); put("model", "model-$index") }
    })
    val settings = JsonObject(catalog.getValue("settings").jsonObject + ("favorites" to stars))
    val config = JsonObject(catalog + mapOf("settings" to settings,
      "providers" to JsonArray(listOf(JsonObject(provider + ("models" to models))))))
    rig.host.onCall("server.getConfig") { Reply.Success(config) }
    rig.host.onStream("subscribeServerConfig") { rig.world.subscribeConfig(it, config) }
    val ref = rig.pair()
    rig.waitForCore { rig.core.facts.value[ref.environmentId]?.favorites?.size == 3 }
    compose.setContent {
      FastThemeProvider {
        FastSheetHost {
          ModelPicker(rig.core, ref.environmentId, null, "/work/project-app",
            RunSettings(ModelPick("codex", "model-0"), RuntimeMode.FullAccess), {}) { _, _, _, _ -> SwitchResult() }
        }
      }
    }
    rig.waitFor(names.last())
    rig.waitFor { rig.shows("Thinking Level") && rig.shows("Permissions") }
    for (name in names) compose.onNodeWithText(name).assertIsDisplayed()
    compose.onNodeWithContentDescription("Favorites").assertIsSelected()
    compose.onNodeWithText("Other 3").assertDoesNotExist()
  }

  @Test fun threeFavoritesHugTheVisiblePage() {
    picker()
    val panel = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL))
      .fetchSemanticsNode().boundsInWindow
    val last = compose.onNodeWithText(names.last()).fetchSemanticsNode().boundsInWindow
    val options = nodes(hasText("Thinking Level") or hasText("Permissions") or hasContentDescription(PickerWords.OPTIONS)).filterNot { it.boundsInWindow.isEmpty }
    val start = options.minOf { it.boundsInWindow.top }
    val end = options.maxOf { it.boundsInWindow.bottom }
    val gap = maxOf(start - last.bottom, panel.bottom - end) / density
    assertTrue(gap <= 96, "Three favorites: panel=${panel.height / density}dp, unused below content=${gap}dp")
  }

  @Test fun pickerLabelsAreFullyVisibleWithoutScrolling() {
    picker()
    button(PickerWords.OPTIONS).performClick()
    val labels = listOf("Thinking Level", "High", "Permissions", "Full access", "Fast mode")
    val clipped = labels.mapNotNull { label ->
      val node = nodes(hasText(label), true).singleOrNull() ?: return@mapNotNull "$label missing"
      val layouts = mutableListOf<TextLayoutResult>()
      val measured = compose.runOnIdle { node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
      val rect = node.boundsInWindow
      val overflow = layouts.any { layout -> (0 until layout.lineCount).any(layout::isLineEllipsized) || layout.getLineEnd(layout.lineCount - 1) < label.length }
      if (measured != true || layouts.isEmpty() || overflow || rect.width + 1 < node.size.width || rect.height + 1 < node.size.height)
        "$label: visible=$rect, measured=${node.size}, overflow=$overflow" else null
    }
    assertTrue(clipped.isEmpty(), "Clipped options: $clipped")
  }

  @Test fun pickerOptionsAreInline() {
    picker()
    val panel = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PickerWords.MODEL))
    val before = panel.fetchSemanticsNode().id
    compose.onNodeWithText("Permissions").assertIsDisplayed()
    compose.onNodeWithText("Fast mode").assertDoesNotExist()
    button(PickerWords.OPTIONS).performClick()
    compose.onNodeWithText("Fast mode").assertIsDisplayed()
    assertTrue(panel.fetchSemanticsNode().id == before)
    compose.onNodeWithText("Models").performClick()
    compose.onNodeWithContentDescription("Favorites").assertIsSelected()
  }
}
