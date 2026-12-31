package dev.deepu.fast.app.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RuntimeShader
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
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
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun shaderCompilesWithAndroid12SkiaSamplerSyntax() {
    assertTrue(GlassShader.contains("backdrop.eval(safe)"))
    RuntimeShader(GlassShader.replace("backdrop.eval(safe)", "sample(backdrop, safe)"))
  }

  @Test
  fun frostedCentersKeepContrastAndBackdropVariationInBothThemes() {
    val dark = mutableStateOf(false)
    val colors = listOf(Color.Black, Color.White, Color.Red, Color.Green, Color.Blue, Color.Yellow)
    var ink = 0f
    compose.setContent {
      FastThemeProvider(dark.value) {
        ink = Fast.colors.foreground.luminance()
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
        for (luma in samples) {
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
  fun offAndFrostedSkipAllocationAndDowngradingReleasesTheBackdrop() {
    var created = 0
    var released = 0
    var compositions = 0
    val tier = mutableStateOf(GlassTier.Off)
    val environment = GlassEnvironment(tier)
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
          Box(Modifier.fillMaxSize().background(Color.Red))
        }) {
          SideEffect { compositions++ }
          Box(Modifier.size(64.dp).glassSurface(GlassStyle.Control, 32.dp, Color.Blue))
        }
      }
    }
    assertEquals(android.graphics.Color.BLUE, drawWindow().getPixel(64, 64))
    assertEquals(0, created)
    compose.runOnIdle { tier.value = GlassTier.Tier1Frosted }
    drawWindow()
    assertEquals(0, created)
    for (next in listOf(GlassTier.Tier2Blurred, GlassTier.Tier3Refractive)) {
      compose.runOnIdle { tier.value = next }
      drawWindow()
      assertEquals(1, created - released)
      compose.runOnIdle { tier.value = GlassTier.Off }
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
