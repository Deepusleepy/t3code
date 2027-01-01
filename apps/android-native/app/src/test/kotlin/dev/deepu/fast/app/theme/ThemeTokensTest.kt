package dev.deepu.fast.app.theme

import android.content.Context
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeTokensTest {
  @Test
  fun glassUsesAppearanceStorageAndSurvivesAppearanceChangesAndRestart() = runBlocking {
    val app = RuntimeEnvironment.getApplication()
    val frame = CompletableDeferred<Unit>()
    coroutineScope {
      val prefs = AppearancePrefs(app, this, frame)
      assertTrue(prefs.state.value.liquidGlass)
      prefs.update { it.copy(liquidGlass = false) }
      frame.complete(Unit)
    }
    coroutineScope { AppearancePrefs(app, this).update { it.copy(mode = ThemeMode.Dark) } }
    assertFalse(coroutineScope { AppearancePrefs(app, this, null) }.state.value.liquidGlass)
    coroutineScope { AppearancePrefs(app, this, null).update { it.copy(liquidGlass = true) } }
    assertTrue(coroutineScope { AppearancePrefs(app, this, null) }.state.value.liquidGlass)
    assertEquals(ThemeMode.Dark, coroutineScope { AppearancePrefs(app, this) }.state.value.mode)
    assertFalse(app.getSharedPreferences("fastLabs", Context.MODE_PRIVATE).contains("liquidGlass"))
  }

  @Test
  fun colorsMatchBothReferencePalettesIncludingRgbaAlpha() {
    fun FastColors.tokens() = listOf(
      screen, groupedBackground, card, cardAlt, surfaceTertiary, control, userBubble,
      foreground, foregroundMuted, foregroundTertiary, border, separator, primary, warningForeground,
      dangerForeground, statusDone, glassMuted, focus,
    ).joinToString(" ") { it.toArgb().toUInt().toString(16) }
    assertEquals(
      "ff0a0a0a ff0a0a0a ff1c1c1e ff29292b ff363638 ff252527 ff19191a " +
        "fffafafa ffa5a5ab ff909097 1cffffff 22ffffff ff469aff ffffb449 ffff605a ff49ce79 ffd2d3d9 ff79b7ff",
      DarkTheme.colors.tokens(),
    )
    assertEquals(
      "ffffffff fff2f2f6 ffffffff fff1f1f3 ffe4e4e7 ffffffff fff2f2f3 " +
        "ff111111 ff66666b ff6d6d72 17141419 1c16161b ff0066d6 ff965400 ffcf302a ff157e41 ff454956 ff154ccb",
      LightTheme.colors.tokens(),
    )
    for (theme in listOf(LightTheme, DarkTheme)) {
      val colors = theme.colors
      for (fill in listOf(colors.dockedIndicator, colors.choice, colors.selection)) {
        assertEquals(fill.red, fill.blue, 0.02f)
        assertEquals(fill.red, fill.green, 0.02f)
      }
    }
  }

  private fun assertContrast(a: Color, b: Color, minimum: Float) {
    val x = a.luminance() + 0.05f
    val y = b.luminance() + 0.05f
    val ratio = maxOf(x, y) / minOf(x, y)
    assertTrue("Expected at least $minimum, got $ratio for $a and $b", ratio >= minimum)
  }

  @Test
  fun textIsReadableOnAllThreeSurfacesInBothThemes() {
    for (theme in listOf(LightTheme, DarkTheme)) with(theme.colors) {
      val text = listOf(
        foreground, foregroundMuted, foregroundTertiary, headerForeground, primaryText, secondaryForeground,
        dangerForeground, warningForeground, placeholder, userBubbleForeground, userBubbleForegroundMuted,
        mdBody, mdStrong, mdLink, mdCodeText, fileLink, statusSky, statusIndigo, statusFuchsia, statusDone,
        statusEmerald, statusRose, statusAmber,
      )
      for (surface in listOf(card, groupedBackground, secondary)) {
        for (color in text) assertContrast(color, surface, 4.5f)
      }
    }
  }

  @Test
  fun switchThumbAndTracksUseTheSameTokensAcrossPalettes() {
    for (theme in listOf(LightTheme, DarkTheme)) with(theme.colors) {
      assertEquals(Color.White, switchThumb)
      assertEquals(Color(0xFF30B85F), switchTrackOn)
      assertEquals(if (isDark) Color(0xFF3A3A3D) else Color(0xFFD8D8DC), switchTrackOff)
      assertEquals(if (isDark) Color(0x17FFFFFF) else Color(0x10000000), choice)
    }
  }

  @Test
  fun typographyKeepsFractionalMetricsAndUntrackedCode() {
    with(DarkTheme.type) {
      assertEquals(23.2f.sp, body.lineHeight)
      assertEquals((-0.016f).em, body.letterSpacing)
      assertEquals(0.em, code.letterSpacing)
      assertEquals(FontWeight(650), title.fontWeight)
      assertEquals(26.4f.sp, title.lineHeight)
      assertEquals(24.25f.sp, assistant.lineHeight)
      assertEquals(13.5f.sp, meta.fontSize)
      assertEquals(listOf(16.sp, 15.sp, 14.sp), listOf(inboxTitle, inboxAction, inboxMeta).map { it.fontSize })
    }
  }

  @Test
  fun reducedMotionMakesAllFourTransitionsImmediate() {
    val times = listOf(FastMotion.QUICK, FastMotion.CONTROL, FastMotion.LIST, FastMotion.NAV)
    assertEquals(listOf(105, 160, 185, 245), times)
    times.forEach { ms ->
      assertTrue(FastMotion.spec<Float>(ms) is SpringSpec)
      assertTrue(FastMotion.spec<Float>(ms, reducedMotion = true) is SnapSpec)
      assertTrue(FastMotion.spec<Float>(ms, reducedMotion = true, exiting = true) is SnapSpec)
    }
  }

  @Test
  fun pressInkIsNeutralAndSelectionDoesNotAddAnOverlay() {
    for (dark in listOf(true, false)) {
      val ink = if (dark) Color.White else Color.Black
      assertEquals(ink.copy(alpha = if (dark) 0.05f else 0.04f), FastPress.Row.overlay(dark))
      assertEquals(ink.copy(alpha = 0.08f), FastPress.Split.overlay(dark))
      assertEquals(Color.Black.copy(alpha = 0.08f), FastPress.Strong.overlay(dark))
      assertEquals(Color.Transparent, FastPress.Circle.overlay(dark))
      assertEquals(Color.Transparent, FastPress.Outline.overlay(dark))
      assertEquals(Color.Transparent, FastPress.Selection.overlay(dark))
    }
  }
}
