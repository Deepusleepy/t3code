package dev.deepu.fast.app.theme

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.foundation.text.LocalAutofillHighlightBrush
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import dev.deepu.fast.app.R
import dev.deepu.fast.app.FastAppTheme
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastSurface
import dev.deepu.fast.app.glass.GlassEnvironment
import dev.deepu.fast.app.glass.GlassTier
import dev.deepu.fast.app.glass.LocalGlass
import dev.deepu.fast.app.settings.AppearanceScreen
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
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
  fun bothThemesKeepAutofillTransparentAndUseTheirOwnSelectionColors() {
    val dark = mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(dark.value) {
        assertEquals(SolidColor(Color.Transparent), LocalAutofillHighlightBrush.current)
        assertEquals(Fast.theme.textSelectionColors, LocalTextSelectionColors.current)
      }
    }
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark.value = night }
      compose.waitForIdle()
      val config = Configuration().apply {
        uiMode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
      }
      val context = ContextThemeWrapper(compose.activity.createConfigurationContext(config), R.style.Theme_Fast)
      val attr = context.obtainStyledAttributes(intArrayOf(android.R.attr.autofilledHighlight))
      try {
        assertEquals(android.R.color.transparent, attr.getResourceId(0, 0))
      } finally {
        attr.recycle()
      }
    }
  }

  @Test
  fun appearanceControlsGlassWithoutChangingThePalette() {
    lateinit var theme: FastTheme
    lateinit var glass: GlassEnvironment
    val prefs = DevicePreferences.get(compose.activity).appearance
    compose.setContent {
      FastAppTheme(systemDark = true) {
        theme = Fast.theme
        glass = LocalGlass.current
        AppearanceScreen(prefs.state.collectAsState().value, prefs::update) {}
      }
    }
    compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Liquid Glass"))
    val row = compose.onNodeWithText("Liquid Glass")
    row.assertIsOn().performClick().assertIsOff()
    assertSame(DarkTheme, theme)
    assertSame(GlassEnvironment.Default, glass)
    row.performClick().assertIsOn()
    assertNotEquals(GlassTier.Off, glass.tier)
  }

  @Test
  fun appearanceOverridesTheSystemAndScalesBodyHeadingsAndCodeTogether() {
    val appearance = mutableStateOf(AppearanceState())
    lateinit var theme: FastTheme
    lateinit var surface: FastTheme
    lateinit var title: androidx.compose.ui.text.TextStyle
    compose.setContent {
      FastThemeProvider(dark = true, appearance = appearance.value) {
        theme = Fast.theme
        FastDesign.Theme(FastSurface.Chats, Fast.colors.isDark) {
          surface = Fast.theme
          title = FastDesign.threadTitle
        }
      }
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
      assertSame(theme.type, surface.type)
      assertEquals(theme.colors.primary, surface.colors.primary)
      assertEquals(theme.colors.screen, surface.colors.screen)
      assertEquals(18.sp, title.fontSize)
      assertEquals(FontFamily.SansSerif, title.fontFamily)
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
