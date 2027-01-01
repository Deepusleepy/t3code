package dev.deepu.fast.app.design

import androidx.compose.foundation.LocalIndication
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.FastTheme
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastColors
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.theme.LocalFastTheme
import dev.deepu.fast.app.theme.LocalFastPalette
import dev.deepu.fast.app.theme.ThemePalette

enum class FastSurface {
  Chats, Inbox, Pulls, Issues, Workflows, Usage, Settings, Thread, NewThread;

  fun canvas(dark: Boolean): Color = when (this) {
    Chats, Inbox, Pulls -> if (dark) Color(0xFF070708) else Color(0xFFF2F2F4)
    Issues, Workflows -> if (dark) Color(0xFF070708) else Color(0xFFF2F2F6)
    Usage, Settings -> if (dark) Color(0xFF0A0A0A) else Color(0xFFF2F2F6)
    Thread, NewThread -> if (dark) Color(0xFF0A0A0A) else Color.White
  }
}

object FastDesign {
  val rootTitle: TextStyle
    @Composable get() = Fast.type.title.copy(letterSpacing = (-0.035f).em)
  val threadTitle: TextStyle
    @Composable get() = Fast.type.body.copy(
      lineHeight = Fast.type.body.fontSize * 1.25f, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.023f).em,
    )
  val threadStatus: TextStyle
    @Composable get() = Fast.type.body.copy(
      fontSize = Fast.type.body.fontSize * (12.5f / 16f), lineHeight = Fast.type.body.fontSize * (15f / 16f),
      letterSpacing = (-0.023f).em,
    )

  fun colors(surface: FastSurface, dark: Boolean) =
    (if (dark) DarkTheme else LightTheme).colors.forSurface(surface, dark, ThemePalette.Default)

  private fun FastColors.forSurface(surface: FastSurface, dark: Boolean, palette: ThemePalette) = copy(
    screen = if (palette == ThemePalette.Default) surface.canvas(dark) else screen,
    foregroundTertiary = if (palette == ThemePalette.Neutral) foregroundMuted else if (dark) Color(0xFF8C8C93) else Color(0xFF75757A),
    statusDone = if (palette == ThemePalette.Neutral) statusDone else if (dark) Color(0xFF49CE79) else Color(0xFF168243),
  )

  @Composable
  internal fun surfaceTheme(surface: FastSurface, dark: Boolean): FastTheme {
    val inherited = LocalFastTheme.current
    val palette = LocalFastPalette.current
    return remember(inherited, palette, surface, dark) {
      val base = if (inherited.colors.isDark == dark) inherited else if (dark) DarkTheme else LightTheme
      FastTheme(base.colors.forSurface(surface, dark, palette), { base.syntax }, inherited.type,
        inherited.space, inherited.radius, inherited.size, inherited.motion)
    }
  }

  @Composable
  fun Theme(surface: FastSurface, dark: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFastTheme provides surfaceTheme(surface, dark), LocalIndication provides FastPressFeedback.Row, content = content)
  }
}
