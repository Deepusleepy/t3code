package dev.deepu.fast.app.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RuntimeShader
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.ui.FastSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassTest {
  private val motion = object : MotionDurationScale {
    override var scaleFactor = 1f
  }

  @OptIn(ExperimentalTestApi::class)
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = motion)

  @Test
  fun shaderCompilesWithAndroid12SkiaSamplerSyntax() {
    assertTrue(GlassShader.contains("backdrop.eval(safe)"))
    RuntimeShader(GlassShader.replace("backdrop.eval(safe)", "sample(backdrop, safe)"))
  }

  private fun GlassStyle.refractedCenter(color: Color, dark: Boolean): Color {
    val luma = color.red * 0.2126f + color.green * 0.7152f + color.blue * 0.0722f
    fun pigment(channel: Float): Float {
      val saturated = (luma + (channel - luma) * saturation(dark)).coerceIn(0f, 1f)
      val distance = if (dark) saturated else 1f - saturated
      return (distance * brightness(dark) - 0.5f) * contrast(dark) + 0.5f
    }
    val red = pigment(color.red)
    val green = pigment(color.green)
    val blue = pigment(color.blue)
    val peak = maxOf(red, green, blue)
    val knee = (if (dark) DarkGlassLimit else LightGlassLimit) / 2f
    val excess = (peak - knee).coerceAtLeast(0f)
    val scale = (minOf(peak, knee) + knee * excess / (excess + knee)) / peak.coerceAtLeast(0.0001f)
    fun channel(value: Float) = if (dark) value * scale else 1f - value * scale
    return Color(channel(red), channel(green), channel(blue))
  }

  @Test
  fun everyTierPreservesPrimaryAndMutedContrastOnBlackWhiteAndSaturatedBackdrops() {
    val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val backdrops = listOf(Color.Black, Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow, Color.Cyan, Color.Magenta)
    for (colors in listOf(LightTheme.colors, DarkTheme.colors)) {
      val dark = colors.isDark
      for (style in GlassStyle.entries) {
        for (tier in GlassTier.entries.filter { it != GlassTier.Off }) {
          val samples = backdrops.map { backdrop ->
            when {
              tier == GlassTier.Tier1Frosted || style == GlassStyle.QuietFrost -> style.frost(dark).compositeOver(backdrop)
              tier == GlassTier.Tier2Blurred -> {
                canvas.drawPaint(Paint().apply {
                  color = backdrop.toArgb()
                  colorFilter = ColorMatrixColorFilter(style.frostedMatrix(dark))
                })
                Color(image.getPixel(32, 32))
              }
              else -> style.refractedCenter(backdrop, dark)
            }
          }
          val label = "$tier $style dark=$dark"
          assertTrue("$label $samples", samples.first().luminance() < samples[1].luminance())
          assertTrue("$label red lost its hue", samples[2].red > samples[2].green)
          for ((index, sample) in samples.withIndex()) {
            for (text in listOf(colors.foreground, colors.foregroundMuted)) {
              val ink = text.luminance()
              val background = sample.luminance()
              val ratio = (maxOf(background, ink) + 0.05f) / (minOf(background, ink) + 0.05f)
              assertTrue("$label backdrop=${backdrops[index]} ink=$text contrast=$ratio", ratio >= 4.5f)
            }
          }
        }
      }
    }
  }

  @Test
  fun frostedCentersKeepContrastAndBackdropVariationInBothThemes() {
    val dark = mutableStateOf(false)
    val colors = listOf(Color.Black, Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow)
    var inks = emptyList<Float>()
    compose.setContent {
      FastThemeProvider(dark.value) {
        inks = listOf(Fast.colors.foreground.luminance(), Fast.colors.foregroundMuted.luminance())
        GlassBackdropHost(GlassEnvironment.Frosted, backdrop = {
          Box(Modifier.fillMaxSize().drawBehind {
            val width = size.width / colors.size
            colors.forEachIndexed { index, color ->
              drawRect(color, Offset(width * index, 0f), Size(width, size.height))
            }
          })
        }) {
          Column {
            for (style in GlassStyle.entries) {
              Box(Modifier.fillMaxWidth().height(64.dp).glassSurface(style, 24.dp))
            }
          }
        }
      }
    }
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark.value = night }
      val image = drawWindow()
      for ((row, style) in GlassStyle.entries.withIndex()) {
        val samples = colors.indices.map { index ->
          val x = image.width * (2 * index + 1) / (2 * colors.size)
          Color(image.getPixel(x, 128 * row + 64)).luminance()
        }
        assertTrue("$style dark=$night $samples", samples.first() < samples[1])
        for (ink in inks) for (luma in samples) {
          val ratio = (maxOf(luma, ink) + 0.05f) / (minOf(luma, ink) + 0.05f)
          assertTrue("$style dark=$night contrast=$ratio", ratio >= 4.5f)
        }
      }
    }
  }

  private fun drawWindow() = compose.runOnIdle {
    val view = compose.activity.window.decorView
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(bitmap))
    bitmap
  }

  @Test
  fun opaqueFrostBlocksBackdropChanges() {
    val environment = GlassEnvironment(GlassTier.Tier1Frosted, opaque = true)
    val color = mutableStateOf(Color.White)
    compose.setContent {
      GlassBackdropHost(environment, backdrop = {
        Box(Modifier.fillMaxSize().background(color.value))
      }) {
        Box(Modifier.size(64.dp).glassSurface(GlassStyle.Panel, 16.dp, Color.Blue.copy(alpha = 0.4f)))
      }
    }
    assertEquals(Color.Blue.toArgb(), drawWindow().getPixel(64, 64))
    compose.runOnIdle { color.value = Color.Black }
    assertEquals(Color.Blue.toArgb(), drawWindow().getPixel(64, 64))
    compose.runOnIdle { environment.opaque = false }
    assertTrue(drawWindow().getPixel(64, 64) != Color.Blue.toArgb())
  }

  @Test
  fun offAndFrostedSkipAllocationAndDowngradingReleasesTheBackdrop() {
    var created = 0
    var released = 0
    var compositions = 0
    val environment = GlassEnvironment(GlassTier.Off)
    lateinit var backdrop: GlassBackdrop
    var recorded: Boolean? = null
    compose.setContent {
      val real = LocalGraphicsContext.current
      val counting = remember(real) {
        object : GraphicsContext by real {
          override fun createGraphicsLayer(): GraphicsLayer {
            created++
            return real.createGraphicsLayer()
          }

          override fun releaseGraphicsLayer(layer: GraphicsLayer) {
            released++
            real.releaseGraphicsLayer(layer)
          }
        }
      }
      CompositionLocalProvider(LocalGraphicsContext provides counting) {
        GlassBackdropHost(environment, backdrop = {
          Box(Modifier.fillMaxSize().drawBehind {
            recorded = backdrop.recording
            drawRect(Color.Red)
          })
        }) {
          backdrop = checkNotNull(LocalGlassBackdrop.current)
          SideEffect { compositions++ }
          Box(Modifier.size(64.dp).glassSurface(GlassStyle.Control, 32.dp, Color.Blue))
        }
      }
    }
    assertEquals(android.graphics.Color.BLUE, drawWindow().getPixel(64, 64))
    assertEquals(0, created)
    compose.runOnIdle { environment.tier = GlassTier.Tier1Frosted }
    drawWindow()
    assertEquals(0, created)
    for (next in listOf(GlassTier.Tier2Blurred, GlassTier.Tier3Refractive)) {
      compose.runOnIdle { environment.tier = next }
      drawWindow()
      assertEquals(1, created - released)
      assertEquals(false, recorded)
      assertTrue(!backdrop.recording)
      compose.runOnIdle { environment.tier = GlassTier.Off }
      drawWindow()
      assertEquals(created, released)
    }
    assertEquals(1, compositions)
  }

  @Test
  fun topSheetOwnsFocusAndBackUntilRemoved() {
    var behindFocused = false
    val nested = mutableStateOf(true)
    lateinit var focus: FocusManager
    compose.setContent {
      focus = LocalFocusManager.current
      GlassBackdropHost(enabled = false, backdrop = {
        Box(Modifier.size(48.dp).onFocusChanged { behindFocused = it.hasFocus }.clickable {})
        FastSheet(true, { dismissals++ }) {
          Box(Modifier.size(60.dp).testTag("first").clickable {})
          FastSheet(nested.value, { nested.value = false }) {
            Box(Modifier.size(60.dp).testTag("second").clickable {})
          }
        }
      })
    }
    compose.onNodeWithTag("second").assertIsDisplayed()
    compose.onNodeWithTag("first").assertDoesNotExist()
    compose.runOnIdle {
      repeat(6) {
        focus.moveFocus(FocusDirection.Next)
        assertTrue(!behindFocused)
      }
      compose.activity.onBackPressedDispatcher.onBackPressed()
    }
    compose.onNodeWithTag("second").assertDoesNotExist()
    compose.onNodeWithTag("first").assertIsDisplayed()
    assertEquals(0, dismissals)
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    assertEquals(1, dismissals)
  }

  private var dismissals = 0
  private var behind = 0

  private fun showSheet(enabled: Boolean = true) {
    val visible = mutableStateOf(true)
    compose.setContent {
      FastThemeProvider {
        GlassBackdropHost(
          if (enabled) GlassEnvironment.Frosted else GlassEnvironment.Default,
          backdrop = {
            Box(Modifier.fillMaxSize().testTag("behind").clickable { behind++ }) {
              Box(Modifier.size(48.dp)) {
                FastSheet(visible.value, {
                  dismissals++
                  visible.value = false
                }) {
                  Box(Modifier.fillMaxWidth().height(220.dp).testTag("panel"))
                }
              }
            }
          },
        )
      }
    }
    val panel = compose.onNodeWithTag("panel").assertIsDisplayed().fetchSemanticsNode()
    assertTrue(panel.boundsInRoot.width > 600f)
    assertNull(ShadowDialog.getLatestDialog())
    compose.onNodeWithTag("behind").assertDoesNotExist()
  }

  private class SheetProbe : Modifier.Node() {
    val origin get() = (findNearestAncestor(GlassSurfaceNode::class) as GlassSurfaceNode).origin
  }

  private data class ProbeElement(val probe: SheetProbe) : ModifierNodeElement<SheetProbe>() {
    override fun create() = probe
    override fun update(node: SheetProbe) = Unit
  }

  @Test
  fun glassOriginTracksOpeningAndHandleDragWithoutRemeasuringOrRecomposing() {
    val visible = mutableStateOf(false)
    val probe = SheetProbe()
    val environment = GlassEnvironment(GlassTier.Tier3Refractive)
    var measurements = 0
    var compositions = 0
    val measure = Modifier.layout { measurable, constraints ->
      measurements++
      val p = measurable.measure(constraints)
      layout(p.width, p.height) { p.place(0, 0) }
    }
    compose.setContent {
      GlassBackdropHost(environment, backdrop = {
        FastSheet(visible.value, { visible.value = false }, measure) {
          SideEffect { compositions++ }
          Box(Modifier.fillMaxWidth().height(220.dp).then(ProbeElement(probe)))
        }
      })
    }
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { visible.value = true }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(64)
    val opening = compose.runOnIdle { probe.origin.y }
    val counts = measurements to compositions
    compose.mainClock.advanceTimeBy(64)
    val halfway = compose.runOnIdle { probe.origin.y }
    compose.mainClock.advanceTimeBy(160)
    val open = compose.runOnIdle { probe.origin.y }
    assertTrue("opening=$opening halfway=$halfway open=$open", opening > halfway && halfway > open)
    compose.onRoot().performTouchInput {
      down(Offset(centerX, open + 14.dp.toPx()))
      moveBy(Offset(0f, 64f))
      moveBy(Offset(0f, 64f))
    }
    compose.mainClock.advanceTimeByFrame()
    compose.runOnIdle {
      assertTrue("open=$open dragged=${probe.origin}", probe.origin.y > open + 64f)
      assertEquals(counts, measurements to compositions)
    }
    compose.onRoot().performTouchInput { cancel() }
    compose.mainClock.autoAdvance = true
    compose.runOnIdle { assertEquals(open, probe.origin.y, 1f) }
  }

  @Test
  fun zeroMotionScaleOpensAndDismissesWithoutTweenFrames() {
    motion.scaleFactor = 0f
    val visible = mutableStateOf(false)
    compose.setContent {
      GlassBackdropHost(GlassEnvironment.Frosted, backdrop = {
        FastSheet(visible.value, { visible.value = false }) {
          Box(Modifier.fillMaxWidth().height(220.dp).testTag("panel"))
        }
      })
    }
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { visible.value = true }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(48)
    val panel = compose.onNodeWithTag("panel").assertIsDisplayed().fetchSemanticsNode()
    assertEquals(440f, panel.boundsInRoot.height, 1f)
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(48)
    compose.onNodeWithTag("panel").assertDoesNotExist()
  }

  private fun showScrollableSheet(scroll: ScrollState) {
    val visible = mutableStateOf(true)
    compose.setContent {
      GlassBackdropHost(GlassEnvironment.Frosted, backdrop = {
        FastSheet(visible.value, {
          dismissals++
          visible.value = false
        }) {
          Column(Modifier.fillMaxWidth().height(300.dp).testTag("list").verticalScroll(scroll)) {
            Box(Modifier.fillMaxWidth().height(410.dp).testTag("item").focusable())
          }
        }
      })
    }
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun pageUpPastTheTopLeavesTheSheetOpenInPlace() {
    val scroll = ScrollState(0)
    showScrollableSheet(scroll)
    val list = compose.onNodeWithTag("list")
    val open = list.fetchSemanticsNode().boundsInRoot.top
    compose.onNodeWithTag("item").requestFocus()
    list.performKeyInput { pressKey(Key.PageDown) }
    compose.runOnIdle { assertTrue(scroll.value > 0) }
    list.performKeyInput { pressKey(Key.PageUp) }
    compose.runOnIdle { assertEquals(0, scroll.value) }
    assertEquals(open, list.fetchSemanticsNode().boundsInRoot.top, 1f)
    assertEquals(0, dismissals)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun liftingStationaryFingerAfterPageUpRestoresTheOpenSheet() {
    showScrollableSheet(ScrollState(0))
    val list = compose.onNodeWithTag("list")
    val open = list.fetchSemanticsNode().boundsInRoot.top
    compose.onNodeWithTag("item").requestFocus()
    list.performTouchInput { down(center) }
    list.performKeyInput { pressKey(Key.PageUp) }
    assertTrue(list.fetchSemanticsNode().boundsInRoot.top > open)
    list.performTouchInput { up() }
    assertEquals(open, list.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    assertEquals(0, dismissals)
  }

  @Test
  fun mouseWheelPastTheTopLeavesTheSheetOpenInPlace() {
    val scroll = ScrollState(0)
    showScrollableSheet(scroll)
    val list = compose.onNodeWithTag("list")
    val open = list.fetchSemanticsNode().boundsInRoot.top
    list.performMouseInput {
      moveTo(center)
      scroll(2f)
    }
    compose.runOnIdle { assertTrue(scroll.value > 0) }
    list.performMouseInput { scroll(-12f) }
    compose.runOnIdle { assertEquals(0, scroll.value) }
    assertEquals(open, list.fetchSemanticsNode().boundsInRoot.top, 1f)
    assertEquals(0, dismissals)
  }

  @Test
  fun cancellingHandleDragPastHalfwayRestoresTheOpenSheet() {
    showSheet()
    val panel = compose.onNodeWithTag("panel")
    val open = panel.fetchSemanticsNode().boundsInRoot.top
    val root = compose.onRoot()
    val height = root.fetchSemanticsNode().boundsInRoot.bottom - open + with(compose.density) { 28.dp.toPx() }
    root.performTouchInput {
      down(Offset(centerX, open - 14.dp.toPx()))
      moveBy(Offset(0f, height * 0.3f))
      moveBy(Offset(0f, height * 0.4f))
    }
    assertTrue(panel.fetchSemanticsNode().boundsInRoot.top > open + height * 0.5f)
    root.performTouchInput { cancel() }
    assertEquals(open, panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    assertEquals(0, dismissals)
  }

  @Test
  fun scrollingReachesTheTopBeforeRemainingDragDismissesTheSheet() {
    val scroll = ScrollState(0)
    showScrollableSheet(scroll)
    val list = compose.onNodeWithTag("list")
    val open = list.fetchSemanticsNode().boundsInRoot.top
    list.performTouchInput { swipeUp(durationMillis = 600) }
    compose.runOnIdle { assertEquals(scroll.maxValue, scroll.value) }
    list.performTouchInput { swipe(center, center + Offset(0f, 150f), 500) }
    compose.runOnIdle {
      assertTrue(scroll.value in 1 until scroll.maxValue)
      assertEquals(0, dismissals)
    }
    assertEquals(open, list.fetchSemanticsNode().boundsInRoot.top, 1f)
    list.performTouchInput { swipeDown(durationMillis = 450) }
    list.assertDoesNotExist()
    assertEquals(0, scroll.value)
    assertEquals(1, dismissals)
  }

  @Test
  fun hostedSheetUsesActivityBackAndConsumesBackWhileExiting() {
    showSheet()
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    assertEquals(1, dismissals)
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(80)
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.mainClock.autoAdvance = true
    compose.onNodeWithTag("panel").assertDoesNotExist()
    compose.onNodeWithTag("behind").assertIsDisplayed()
    assertEquals(1, dismissals)
  }

  @Test
  fun scrimConsumesInputAndBlankPanelSpaceDoesNotDismiss() {
    showSheet()
    compose.onNodeWithTag("panel").performTouchInput { click() }
    assertEquals(0, dismissals)
    compose.onRoot().performTouchInput { click(Offset(40f, 120f)) }
    compose.onNodeWithTag("panel").assertDoesNotExist()
    assertEquals(1, dismissals)
    assertEquals(0, behind)
  }

  @Test
  fun hostedSolidSheetKeepsDragDismissal() {
    showSheet(enabled = false)
    compose.onNodeWithTag("panel").performTouchInput { swipeDown() }
    compose.onNodeWithTag("panel").assertDoesNotExist()
    assertEquals(1, dismissals)
  }
}
