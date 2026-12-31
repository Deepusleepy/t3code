package dev.deepu.fast.app.theme

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.settings.AppearanceState
import dev.deepu.fast.app.settings.TextSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppearanceThemeTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  @Test
  fun appearanceControlsGlassWithoutChangingThePalette() {
    lateinit var theme: FastTheme
    compose.setContent {
      FastThemeProvider(dark = true) {
        theme = Fast.theme
        LiquidGlassRow()
      }
    }
    val row = compose.onNodeWithText("Liquid Glass")
    row.assertIsOn().performClick().assertIsOff()
    assertSame(DarkTheme, theme)
    row.performClick().assertIsOn()
  }

  @Test
  fun appearanceOverridesTheSystemAndScalesBodyHeadingsAndCodeTogether() {
    val appearance = mutableStateOf(AppearanceState())
    lateinit var theme: FastTheme
    compose.setContent {
      FastThemeProvider(dark = true, appearance = appearance.value) { theme = Fast.theme }
    }
    compose.runOnIdle {
      assertSame(DarkTheme, theme)
      assertNotEquals(FontFamily.SansSerif, theme.type.sans)
      assertEquals(16.sp, theme.type.body.fontSize)
      appearance.value = AppearanceState(ThemeMode.Light, ThemePalette.Ocean, FontChoice.System, TextSize.Large)
    }
    compose.runOnIdle {
      assertEquals(LightTheme.colors.withPalette(ThemePalette.Ocean, compose.activity), theme.colors)
      assertEquals(FontFamily.SansSerif, theme.type.body.fontFamily)
      assertEquals(18.sp, theme.type.body.fontSize)
      assertEquals(23.2f.sp * 1.125f, theme.type.body.lineHeight)
      assertEquals(21.sp * 1.125f, theme.type.headings.first().fontSize)
      assertEquals(18.sp * 0.875f, theme.type.code.fontSize)
      assertEquals(FontFamily.Monospace, theme.type.code.fontFamily)
      appearance.value = AppearanceState(textSize = TextSize.Compact)
    }
    compose.runOnIdle {
      assertEquals(14.sp, theme.type.body.fontSize)
      assertEquals(DarkTheme.type.sans, theme.type.body.fontFamily)
    }
  }
}
