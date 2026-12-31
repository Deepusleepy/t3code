package dev.deepu.fast.app.theme

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.settings.AppearancePrefs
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
      val prefs = ThemePrefs(app, this, frame)
      assertTrue(prefs.state.value.liquidGlassEnabled)
      prefs.update { it.copy(liquidGlassEnabled = false) }
      frame.complete(Unit)
    }
    val appearance = AppearancePrefs(app)
    appearance.set(appearance.state.value.copy(mode = ThemeMode.Dark))
    assertFalse(coroutineScope { ThemePrefs(app, this, null) }.state.value.liquidGlassEnabled)
    coroutineScope { ThemePrefs(app, this, null).update { it.copy(liquidGlassEnabled = true) } }
    assertTrue(coroutineScope { ThemePrefs(app, this, null) }.state.value.liquidGlassEnabled)
    assertEquals(ThemeMode.Dark, AppearancePrefs(app).state.value.mode)
    assertFalse(app.getSharedPreferences("fastLabs", Context.MODE_PRIVATE).contains("liquidGlassEnabled"))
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
        "fffafafa ffa5a5ab ff8c8c93 1cffffff 22ffffff ff469aff ffffb449 ffff605a ff49ce79 ffd2d3d9 ff79b7ff",
      DarkTheme.colors.tokens(),
    )
    assertEquals(
      "ffffffff fff2f2f6 ffffffff fff1f1f3 ffe4e4e7 ffffffff fff2f2f3 " +
        "ff111111 ff66666b ff75757a 17141419 1c16161b ff0066d6 ff965400 ffcf302a ff168243 ff454956 ff154ccb",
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
      assertEquals(ms, FastMotion.spec<Float>(ms).durationMillis)
      assertEquals(0, FastMotion.spec<Float>(ms, reducedMotion = true).durationMillis)
      assertEquals(0, FastMotion.spec<Float>(ms, reducedMotion = true, exiting = true).durationMillis)
    }
  }

  @Test
  fun pressInkIsNeutralAndInvertsOnlyForStrongButtons() {
    for (dark in listOf(true, false)) {
      val ink = if (dark) Color.White else Color.Black
      val inverse = if (dark) Color.Black else Color.White
      assertEquals(ink.copy(alpha = if (dark) 0.098f else 0.073f), FastPress.Row.overlay(dark))
      assertEquals(FastPress.Row.overlay(dark), FastPress.Split.overlay(dark))
      assertEquals(ink.copy(alpha = if (dark) 0.14f else 0.09f), FastPress.Circle.overlay(dark))
      assertEquals(inverse.copy(alpha = 0.19f), FastPress.Strong.overlay(dark))
    }
  }
}
