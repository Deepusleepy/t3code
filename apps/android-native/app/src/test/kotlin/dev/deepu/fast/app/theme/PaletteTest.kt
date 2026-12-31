package dev.deepu.fast.app.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaletteTest {
  @Test
  fun cardsComposerAndNavigationRemainDistinctInBothAppearances() {
    for (theme in listOf(DarkTheme, LightTheme)) {
      assertEquals(theme.colors.inlineCodeBg, theme.assistantMd.codeSpan.background)
      for (palette in ThemePalette.entries) {
        val colors = theme.colors.withPalette(palette, RuntimeEnvironment.getApplication())
        with(colors) {
          fun checkContrast(a: Color, b: Color, minimum: Float) {
            val x = a.luminance() + 0.05f
            val y = b.luminance() + 0.05f
            val ratio = maxOf(x, y) / minOf(x, y)
            assertTrue("$palette dark=$isDark expected $minimum, got $ratio for $a and $b", ratio >= minimum)
          }
          assertEquals(3, setOf(border, borderSubtle, separator).size)
          assertNotEquals(dockedSelected, dockedUnselected)
          checkContrast(card, border, 1.10f)
          checkContrast(composerSurface, composerBorder, 1.10f)
          checkContrast(card, selectedRow, 1.10f)
          checkContrast(dockedBarBg, dockedIndicator, 1.2f)
          checkContrast(dockedSelected, dockedIndicator, 4.5f)
          checkContrast(dockedUnselected, dockedBarBg, 4.5f)
          checkContrast(foregroundMuted, groupedCard, 4.5f)
          checkContrast(primaryText, card, 4.5f)
          checkContrast(primaryText, screen, 4.5f)
          checkContrast(primaryText, groupedCard, 4.5f)
          checkContrast(primaryForeground, primary, 4.5f)
          assertEquals(0f, scrim.luminance())
          assertTrue(scrim.alpha in 0.2f..0.5f)
        }
      }
    }
  }

  @Test
  fun androidFourteenUsesTheSystemAccent() {
    val context = RuntimeEnvironment.getApplication()
    val colors = DarkTheme.colors.withPalette(ThemePalette.MaterialYou, context)
    assertEquals(Color(context.getColor(android.R.color.system_accent1_200)), colors.primary)
  }

  @Test
  @Config(sdk = [30])
  fun androidElevenUsesTheDefaultPaletteWithoutSystemToneResources() {
    for (theme in listOf(DarkTheme, LightTheme)) {
      assertSame(theme.colors, theme.colors.withPalette(ThemePalette.MaterialYou, RuntimeEnvironment.getApplication()))
    }
  }
}
