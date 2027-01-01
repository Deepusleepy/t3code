package dev.deepu.fast.app.glass

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.graphics.Bitmap
import androidx.compose.ui.test.onNodeWithContentDescription
import dev.deepu.fast.app.sidechat.SecretRequestSheet
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.sidechat.SecretRequest
import dev.deepu.fast.core.sidechat.SecretStatus
import dev.deepu.fast.core.domain.Visibility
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import dev.deepu.fast.app.details.DetailsFrame
import dev.deepu.fast.app.details.DetailsMotion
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
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.theme.ProviderIcons
import dev.deepu.fast.app.ui.FastSheet
import dev.deepu.fast.app.ui.PageBackdrop
import dev.deepu.fast.app.projects.SettingsPage
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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

  private fun nativeShader(code: String) = RuntimeShader(
    code.replace("backdrop.eval(safe)", "sample(backdrop, safe)")
      .replace("backdrop.eval(fragCoord + interiorBias)", "sample(backdrop, fragCoord + interiorBias)"),
  )

  @Test
  fun shaderCompilesWithAndroid12SkiaSamplerSyntax() {
    nativeShader(PillShader)
  }

  @Test
  fun panelsLiftTheBodyAndOnlyAnchoredSheetsHaveSquareBottomCorners() {
    val image = Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888)
    val source = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    source.eraseColor(android.graphics.Color.BLACK)
    val clamp = android.graphics.Shader.TileMode.CLAMP
    val canvas = object : Canvas(image) {
      override fun isHardwareAccelerated() = true
    }
    for (style in listOf(GlassStyle.Panel, GlassStyle.TitlePanel)) {
      for (sheet in listOf(false, true)) {
        val shader = nativeShader(PanelShader)
        GlassLens.configure(shader, Size(240f, 180f), 56f, 2f, style, dark = true, stretch = true, sheet = sheet)
        shader.setInputShader("backdrop", android.graphics.BitmapShader(source, clamp, clamp))
        image.eraseColor(android.graphics.Color.TRANSPARENT)
        canvas.drawPaint(Paint().also { it.shader = shader })
        val center = android.graphics.Color.red(image.getPixel(120, 90))
        assertTrue(center in 32..34)
        assertTrue(android.graphics.Color.red(image.getPixel(120, 0)) > center + 40)
        assertEquals(0, android.graphics.Color.alpha(image.getPixel(0, 0)))
        assertEquals(if (sheet) 255 else 0, android.graphics.Color.alpha(image.getPixel(0, 179)))
      }
    }
  }

  @Test
  fun fullResolutionRimAndReadableGlassInterior() {
    val image = Bitmap.createBitmap(176, 88, Bitmap.Config.ARGB_8888)
    val pill = nativeShader(PillShader)
    val paint = Paint()
    val source = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    val clamp = android.graphics.Shader.TileMode.CLAMP
    val canvas = object : Canvas(image) {
      override fun isHardwareAccelerated() = true
    }
    fun render(color: Int, style: GlassStyle, dark: Boolean, stretch: Boolean = false) {
      val shader = pill
      GlassLens.configure(shader, Size(176f, 88f), 44f, 2f, style, dark, stretch)
      source.eraseColor(color)
      shader.setInputShader("backdrop", android.graphics.BitmapShader(source, clamp, clamp))
      paint.shader = shader
      canvas.drawPaint(paint)
    }
    fun red(x: Int, y: Int) = android.graphics.Color.red(image.getPixel(x, y))
    for (dark in listOf(true, false)) {
      for (style in listOf(GlassStyle.Thumb, GlassStyle.Control)) {
        for (gray in listOf(0, 64, 255)) {
          render(android.graphics.Color.rgb(gray, gray, gray), style, dark)
          val expected = ((0.6f * gray + 0.126f * 255) * (if (dark) 1f else 1.32f)).coerceAtMost(255f)
          val tinted = expected * 0.85f + 0.15f * (if (dark) 37 else 255)
          val center = red(88, 44).toFloat()
          if (dark) assertEquals(tinted, center, 1.1f)
          else assertTrue("gray=$gray center=$center", center in when (gray) {
            0 -> 205f..209f
            64 -> 210f..214f
            else -> 244f..249f
          })
          if (gray == 0) {
            assertTrue("top=${red(88, 0)} inset=${red(88, 4)}", red(88, 0) > red(88, 4) + 30)
            if (style == GlassStyle.Thumb) {
              assertTrue(red(88, 0) > red(88, 87))
              assertTrue(red(0, 44) > red(175, 44))
            } else {
              assertTrue(red(88, 0) > red(0, 44) + 30)
              assertEquals(red(88, 0), red(88, 87))
            }
          }
        }
      }
    }
    for (color in listOf(Color.Black, Color(0xFF141F4B), Color(0xFF6749AD), Color.Blue, Color.Red, Color.White)) {
      render(color.toArgb(), GlassStyle.Control, false, stretch = true)
      val background = Color(image.getPixel(88, 44)).luminance() + 0.05f
      assertTrue(background / (LightTheme.colors.glassMuted.luminance() + 0.05f) >= 5.5f)
      assertTrue(background / (ProviderIcons.claudeOnLightGlass.luminance() + 0.05f) >= 3f)
    }
  }

  @Test
  fun cssFilterPresetsPreserveControlHighlightsAndInvertLightPanels() {
    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    fun filtered(style: GlassStyle, dark: Boolean, color: Color): Color {
      Canvas(bitmap).drawPaint(Paint().apply {
        this.color = color.toArgb()
        colorFilter = ColorMatrixColorFilter(style.colorMatrix(dark))
      })
      return Color(bitmap.getPixel(0, 0))
    }
    val styles = listOf(GlassStyle.Control, GlassStyle.Composer, GlassStyle.Panel, GlassStyle.TitlePanel)
    assertEquals(listOf(6f, 14f, 12f, 10f), styles.map { it.sigmaDp })
    assertEquals(listOf(0.5f, 0.25f, 0.25f, 0.25f), styles.map { it.sampleScale })
    assertEquals(0.5f, GlassStyle.Thumb.sampleScale)
    for (style in styles) {
      val sigma = style.sigmaDp * 2.75f
      assertEquals(sigma, radiusForSigma(sigma) * 0.57735f + 0.5f, 0.001f)
    }
    for (dark in listOf(true, false)) {
      assertEquals(Color.White, filtered(GlassStyle.Control, dark, Color.White))
      assertEquals(Color.Red, filtered(GlassStyle.Composer, dark, Color.Red))
    }
    assertEquals(0.34f, filtered(GlassStyle.Panel, true, Color.White).red, 0.003f)
    assertEquals(0.81f, filtered(GlassStyle.Panel, false, Color.Black).red, 0.003f)
    assertEquals(0.54f, filtered(GlassStyle.TitlePanel, true, Color.White).red, 0.003f)
    assertEquals(0.72f, filtered(GlassStyle.TitlePanel, false, Color.Black).red, 0.003f)
  }

  private fun drawWindow() = compose.runOnIdle {
    val view = compose.activity.window.decorView
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(bitmap))
    bitmap
  }

  @Test
  fun nestedPageHeaderUsesItsOwnBackdropWhileSheetsSampleTheWindow() {
    lateinit var window: GlassBackdrop
    lateinit var header: GlassBackdrop
    lateinit var sheet: GlassBackdrop
    val open = mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(dark = true) {
        WindowGlassHost(true, Modifier) {
          window = checkNotNull(LocalGlassBackdrop.current)
          assertSame(window, rememberGlassBackdrop())
          PageBackdrop {
            SettingsPage("T3 Connect", {}, actions = {
              header = checkNotNull(LocalGlassBackdrop.current)
            }) {
              Box(Modifier.fillMaxSize().background(Color.Red))
            }
            FastSheet(open.value, { open.value = false }) {
              sheet = checkNotNull(LocalGlassBackdrop.current)
              Box(Modifier.size(48.dp).testTag("sheet"))
            }
          }
        }
      }
    }
    compose.waitUntil(15000) { compose.runOnIdle { window.layer != null && header.layer != null } }
    compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    compose.runOnIdle {
      assertNotSame(window, header)
      assertNotSame(window.layer, header.layer)
      assertTrue(!header.recording)
      open.value = true
    }
    compose.onNodeWithTag("sheet").assertIsDisplayed()
    compose.runOnIdle {
      assertSame(window, sheet)
      assertTrue(!sheet.recording)
    }
  }

  @Test
  fun opaqueFrostBlocksBackdropChanges() {
    val environment = GlassEnvironment(GlassTier.Tier1Frosted)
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
  }

  private class LayerCounts {
    var created = 0
    var released = 0
    val active get() = created - released

    @Composable
    fun Provide(content: @Composable () -> Unit) {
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
      CompositionLocalProvider(LocalGraphicsContext provides counting, content = content)
    }
  }

  @Composable
  private fun GlassControl() {
    Box(Modifier.size(64.dp).glassSurface(GlassStyle.Control, 32.dp, Color.Blue))
  }

  @Test
  fun offAndFrostedSkipAllocationAndDowngradingReleasesTheBackdrop() {
    val layers = LayerCounts()
    var compositions = 0
    val environment = GlassEnvironment(GlassTier.Off)
    lateinit var backdrop: GlassBackdrop
    var recorded: Boolean? = null
    compose.setContent {
      layers.Provide {
        GlassBackdropHost(environment, backdrop = {
          Box(Modifier.fillMaxSize().drawBehind {
            recorded = backdrop.recording
            drawRect(Color.Red)
          })
        }) {
          backdrop = checkNotNull(LocalGlassBackdrop.current)
          SideEffect { compositions++ }
          GlassControl()
        }
      }
    }
    assertEquals(android.graphics.Color.BLUE, drawWindow().getPixel(64, 64))
    assertEquals(0, layers.created)
    compose.runOnIdle { environment.tier = GlassTier.Tier1Frosted }
    drawWindow()
    assertEquals(0, layers.created)
    for (next in listOf(GlassTier.Tier2Blurred, GlassTier.Tier3Refractive)) {
      compose.runOnIdle { environment.tier = next }
      drawWindow()
      assertEquals(3, layers.active)
      assertTrue(backdrop.layer != null)
      assertEquals(false, recorded)
      assertTrue(!backdrop.recording)
      compose.runOnIdle { environment.tier = GlassTier.Off }
      drawWindow()
      assertEquals(0, layers.active)
      assertNull(backdrop.layer)
    }
    assertEquals(1, compositions)
  }

  @Test
  fun bandSharesOneCropAcrossResizesAndKeepsOtherStylesIndependent() {
    val layers = LayerCounts()
    val environment = GlassEnvironment(GlassTier.Tier2Blurred)
    val width = mutableStateOf(44.dp)
    val show = mutableStateOf(true)
    lateinit var band: BlurBand
    compose.setContent {
      layers.Provide {
        GlassBackdropHost(environment, backdrop = { Box(Modifier.fillMaxSize().background(Color.Red)) }) {
          if (show.value) GlassBlurBand(GlassStyle.Control) { modifier ->
            Row(Modifier.padding(10.dp).then(modifier)) {
              LocalBlurBand.current?.let { band = it }
              repeat(3) { Box(Modifier.size(width.value, 44.dp).glassSurface(GlassStyle.Control, 22.dp)) }
              Box(Modifier.size(width.value, 44.dp).glassSurface(GlassStyle.Composer, 22.dp))
            }
          }
        }
      }
    }
    drawWindow()
    assertEquals(7, layers.active)
    val initial = layers.created
    val sample = band.layer
    assertEquals(Offset(20f, 20f), band.origin)
    assertEquals(212, sample.size.width)
    compose.runOnIdle { width.value = 60.dp }
    drawWindow()
    assertEquals(initial, layers.created)
    assertEquals(276, sample.size.width)
    compose.runOnIdle { show.value = false }
    drawWindow()
    assertTrue(sample.isReleased)
    assertEquals(1, layers.active)
    compose.runOnIdle { environment.tier = GlassTier.Tier1Frosted }
    drawWindow()
    assertEquals(0, layers.active)
  }

  @Test
  fun topSheetOwnsFocusAndBackUntilRemoved() {
    var behindFocused = false
    val nested = mutableStateOf(true)
    lateinit var focus: FocusManager
    compose.setContent {
      focus = LocalFocusManager.current
      GlassBackdropHost(enabled = false, modifier = Modifier.background(Color.White), backdrop = {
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
          modifier = Modifier.background(Color.White),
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
  fun failedGlassOperationsLimitNewAndExistingSurfaces() {
    val environment = GlassEnvironment(GlassTier.Tier3Refractive)
    val isolated = Snapshot.takeMutableSnapshot()
    try {
      isolated.enter {
        assertNull(glassOperation<Unit>(GlassTier.Tier3Refractive) { error("Unsupported shader uniform") })
        assertEquals(GlassTier.Tier2Blurred, environment.tier)
        assertNull(glassOperation<Unit>(GlassTier.Tier2Blurred) { throw UnsupportedOperationException() })
        assertEquals(GlassTier.Tier1Frosted, environment.tier)
        assertEquals(GlassTier.Tier1Frosted, GlassEnvironment(GlassTier.Tier3Refractive).tier)
      }
    } finally {
      isolated.dispose()
    }
  }

  @Test
  fun coldDetailsAnimateThenTrackPixelsWithAFixedGlassOrigin() {
    val probe = SheetProbe()
    val environment = GlassEnvironment(GlassTier.Tier3Refractive)
    lateinit var panel: DetailsMotion
    var compositions = 0
    compose.setContent {
      val scope = rememberCoroutineScope()
      panel = remember { DetailsMotion(scope, 1400f, false) {} }
      GlassBackdropHost(environment, backdrop = {}, chrome = {
        if (panel.mounted) DetailsFrame(panel.progress, {}, {
          Box(Modifier.fillMaxWidth().height(16.dp).testTag("foot").then(ProbeElement(probe)))
        }, anchorBottom = 54.dp, pull = panel.pull {}, motion = panel) {
          SideEffect { compositions++ }
          Box(Modifier.fillMaxWidth().height(320.dp))
        }
      })
    }
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { panel.settle(true) }
    compose.mainClock.advanceTimeBy(96)
    val partial = compose.runOnIdle { panel.progress() }
    assertTrue("First open was $partial", partial > 0f && partial < 1f)
    compose.mainClock.advanceTimeBy(220)
    fun bottom() = compose.onNodeWithTag("foot").fetchSemanticsNode().boundsInRoot.bottom
    val open = bottom()
    val origin = compose.runOnIdle { probe.origin }
    assertEquals(120f, origin.y, 1f)
    val count = compositions
    for (start in listOf(72.dp, 104.dp)) {
      compose.onRoot().performTouchInput {
        down(Offset(centerX, start.toPx()))
        moveBy(Offset(0f, -32.dp.toPx()))
      }
      compose.mainClock.advanceTimeByFrame()
      val first = bottom()
      compose.onRoot().performTouchInput { moveBy(Offset(0f, -64.dp.toPx())) }
      compose.mainClock.advanceTimeByFrame()
      assertEquals("Gesture from $start", first - 128f, bottom(), 1f)
      compose.onRoot().performTouchInput { cancel() }
      compose.mainClock.advanceTimeBy(600)
      assertEquals(open, bottom(), 1f)
    }
    compose.runOnIdle { panel.grab(); panel.move(-128f) }
    compose.mainClock.advanceTimeByFrame()
    assertEquals(open - 128f, bottom(), 1f)
    compose.runOnIdle {
      assertEquals(origin, probe.origin)
      assertEquals(count, compositions)
      panel.release(-1500f)
    }
    compose.mainClock.advanceTimeBy(48)
    val closing = bottom()
    compose.runOnIdle { panel.grab(); panel.move(128f) }
    compose.mainClock.advanceTimeByFrame()
    assertEquals(closing + 128f, bottom(), 1f)
    compose.runOnIdle { panel.cancel() }
    compose.mainClock.autoAdvance = true
    compose.onNodeWithTag("foot").assertDoesNotExist()
  }

  @Test
  fun layerMovesWhileGlassOriginAndLayoutStayFixed() {
    val visible = mutableStateOf(false)
    val probe = SheetProbe()
    val environment = GlassEnvironment(GlassTier.Tier3Refractive)
    var placements = 0
    var measurements = 0
    var compositions = 0
    val measure = Modifier.layout { measurable, constraints ->
      measurements++
      val p = measurable.measure(constraints)
      layout(p.width, p.height) { placements++; p.place(0, 0) }
    }
    compose.setContent {
      GlassBackdropHost(environment, Modifier.background(Color.White), backdrop = {
        FastSheet(visible.value, { visible.value = false }, measure) {
          SideEffect { compositions++ }
          Box(Modifier.fillMaxWidth().height(220.dp).testTag("moving").then(ProbeElement(probe)))
        }
      })
    }
    compose.mainClock.autoAdvance = false
    compose.runOnIdle { visible.value = true }
    Snapshot.sendApplyNotifications()
    compose.mainClock.advanceTimeBy(64)
    val panel = compose.onNodeWithTag("moving")
    fun top() = panel.fetchSemanticsNode().boundsInRoot.top
    val opening = top()
    val origin = compose.runOnIdle { probe.origin }
    val counts = Triple(measurements, placements, compositions)
    compose.mainClock.advanceTimeBy(64)
    val halfway = top()
    compose.mainClock.advanceTimeBy(480)
    val open = top()
    assertTrue("opening=$opening halfway=$halfway open=$open", opening > halfway && halfway > open)
    compose.onRoot().performTouchInput {
      down(Offset(centerX, open - 14.dp.toPx()))
      moveBy(Offset(0f, 64f))
      moveBy(Offset(0f, 64f))
    }
    compose.mainClock.advanceTimeByFrame()
    assertTrue(top() > open + 64f)
    compose.runOnIdle {
      assertEquals(origin, probe.origin)
      assertEquals(counts, Triple(measurements, placements, compositions))
    }
    compose.onRoot().performTouchInput { cancel() }
    compose.mainClock.autoAdvance = true
    assertEquals(open, top(), 1f)
  }

  @Test
  fun secureHostProtectsBothInlineSheetsAndExistingSecretRequests() {
    val mode = mutableStateOf(1)
    val request = SecretRequest(ThreadId("thread"), ItemId("item"), "Access token", "Build", SecretStatus.Pending, Visibility.Local)
    fun secure() = compose.activity.window.attributes.flags and FLAG_SECURE != 0
    compose.setContent {
      FastThemeProvider {
        WindowGlassHost(false, Modifier) {
          when (mode.value) {
            1 -> FastSheet(true, {}, secure = true) { Box(Modifier.size(48.dp).testTag("secure")) }
            2 -> SecretRequestSheet(EnvironmentId("host"), request, { _, _ -> }) {}
          }
        }
      }
    }
    compose.onNodeWithTag("secure").assertIsDisplayed()
    compose.runOnIdle {
      assertTrue(secure())
      assertNull(ShadowDialog.getLatestDialog())
      mode.value = 0
    }
    compose.runOnIdle {
      assertTrue(!secure())
      mode.value = 2
    }
    compose.onNodeWithContentDescription("Access token").assertIsDisplayed()
    compose.runOnIdle {
      assertTrue(secure())
      mode.value = 0
    }
    compose.runOnIdle { assertTrue(!secure()) }
  }

  @Test
  fun zeroMotionScaleOpensAndDismissesWithoutTweenFrames() {
    motion.scaleFactor = 0f
    val visible = mutableStateOf(false)
    compose.setContent {
      GlassBackdropHost(GlassEnvironment.Frosted, Modifier.background(Color.White), backdrop = {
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
      GlassBackdropHost(GlassEnvironment.Frosted, Modifier.background(Color.White), backdrop = {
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
