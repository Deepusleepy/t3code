package dev.deepu.fast.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.theme.ProviderMark
import java.io.File
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KitRenderTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val folder = System.getenv("KIT_SHOTS")?.let(::File)

  @Test fun light() = render(false)
  @Test fun dark() = render(true)
  @Test fun homeLight() = home(false)
  @Test fun homeDark() = home(true)

  private fun home(dark: Boolean) {
    assumeNotNull(folder)
    rig.pair()
    rig.show(dark = dark)
    rig.waitFor("Fix scroll jump")
    capture(if (dark) "home-dark" else "home-light")
    compose.onNodeWithContentDescription("Inbox").performClick()
    rig.waitFor("Inbox")
    compose.onNodeWithContentDescription("Chats").performClick()
  }

  private fun render(dark: Boolean) {
    assumeNotNull(folder)
    compose.setContent { FastThemeProvider(dark) { Showcase() } }
    capture(if (dark) "kit-dark" else "kit-light")
  }

  private fun capture(name: String) {
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(bitmap))
      File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
  }
}

@Composable
private fun Showcase() {
  val colors = Fast.colors
  val type = Fast.type
  val md = Fast.theme.assistantMd
  Column(Modifier.fillMaxSize().background(colors.screen)) {
    AppBar("Chats", "3 projects", null) {
      IconButton(Glyphs.Search, "Search", {})
      IconButton(Glyphs.Filters, "Filters", {})
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
      GroupedCard(header = "Projects") {
        GroupedRow("Atlas", subtitle = "Review the release notes", leading = { ProjectChip("Atlas", size = 24.dp) }, trailing = { ProviderMark("codex", account = "Work") })
        GroupedDivider()
        GroupedRow("Garden", subtitle = "Fix the search layout", leading = { ProjectChip("Garden", size = 24.dp) }, trailing = { ProviderMark("claude") })
        GroupedDivider()
        GroupedRow("Camera", subtitle = "Run the Android tests", leading = { ProjectChip("Camera", size = 24.dp) }, trailing = { ProviderMark("gemini") })
      }
      GroupedCard(header = "Preferences") {
        GroupedRow("Appearance", value = "System", leading = { Icon(Glyphs.Eye, colors.icon, 22.dp) }, onClick = {})
        GroupedDivider()
        GroupedRow("Notifications", leading = { Icon(Glyphs.Inbox, colors.icon, 22.dp) }, trailing = { FastSwitch(true, {}) })
        GroupedDivider()
        GroupedRow("Archive on settle", leading = { Icon(Glyphs.Archive, colors.icon, 22.dp) }, trailing = { FastSwitch(false, {}) })
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (id in listOf("codex", "claude", "antigravity", "gemini", "cursor", "opencode", "grok", "kiro", "pi", "copilot", "evalBot")) {
          ProviderMark(id)
        }
      }
      BasicText(
        buildAnnotatedString {
          append("Updated ")
          withStyle(md.codeSpan) { append("Theme.kt") }
          append(" and ")
          withStyle(md.codeSpan) { append("Icons.kt") }
          append(".")
        },
        style = type.body.copy(color = colors.foreground),
      )
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        BottomNav(listOf(NavTab("Chats", Glyphs.Message) {}, NavTab("Inbox", Glyphs.Inbox, 3) {}, NavTab("Settings", Glyphs.Settings) {}), 0, rememberBarShrink(), Modifier.weight(1f))
        Box(Modifier.padding(start = 12.dp).size(Fast.size.navBar).background(colors.primary, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
          Icon(Glyphs.Pencil, colors.primaryForeground, Fast.size.icon)
        }
      }
    }
  }
}
