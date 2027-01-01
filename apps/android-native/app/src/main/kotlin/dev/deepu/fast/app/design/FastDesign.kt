package dev.deepu.fast.app.design

import androidx.compose.foundation.LocalIndication
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.theme.DarkTheme
import dev.deepu.fast.app.theme.FastTheme
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.theme.LocalFastTheme
import dev.deepu.fast.app.theme.makeType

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
  private val type by lazy { makeType(FontChoice.System, 16) }
  val rootTitle by lazy { type.title.copy(letterSpacing = (-0.035f).em) }
  val threadTitle = TextStyle(
    fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 20.sp,
    fontWeight = FontWeight.SemiBold, letterSpacing = (-0.023f).em,
  )
  val threadStatus = threadTitle.copy(fontSize = 12.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Normal)

  fun colors(surface: FastSurface, dark: Boolean) = (if (dark) DarkTheme else LightTheme).colors.copy(
    screen = surface.canvas(dark),
    foregroundTertiary = if (dark) Color(0xFF8C8C93) else Color(0xFF75757A),
    statusDone = if (dark) Color(0xFF49CE79) else Color(0xFF168243),
  )

  @Composable
  fun Theme(surface: FastSurface, dark: Boolean, content: @Composable () -> Unit) {
    val theme = remember(surface, dark) {
      val base = if (dark) DarkTheme else LightTheme
      FastTheme(colors(surface, dark), { base.syntax }, type, base.space, base.radius, base.size, base.motion)
    }
    CompositionLocalProvider(LocalFastTheme provides theme, LocalIndication provides FastPressFeedback.Row, content = content)
  }
}
