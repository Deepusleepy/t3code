package dev.deepu.fast.app.projects

import androidx.compose.foundation.background
import dev.deepu.fast.app.settings.SettingDivider
import dev.deepu.fast.app.settings.SettingRow
import dev.deepu.fast.app.settings.SettingsCard
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.deepu.fast.app.design.*
import dev.deepu.fast.app.glass.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.Txt

internal val Laptop = Glyph("M4 16V6q0 -2 2 -2H18q2 0 2 2V16Z M2 19H22L20 20H4Z")
internal val Desktop = Glyph("M4 3H20q2 0 2 2V15q0 2 -2 2H4q-2 0 -2 -2V5q0 -2 2 -2Z M12 17V21 M7 21H17")
internal val BranchIcon = Glyph("M8 7a3 3 0 1 1-6 0a3 3 0 1 1 6 0 M22 7a3 3 0 1 1-6 0a3 3 0 1 1 6 0 M22 18a3 3 0 1 1-6 0a3 3 0 1 1 6 0 M8 7H16 M8 7q4 0 4 5q0 6 4 6")
internal val FolderIcon = Glyph("M2 7q0 -3 3 -3H9L12 7H19q3 0 3 3V17q0 3 -3 3H5q-3 0 -3 -3Z M2 10H22")
internal fun computerIcon(label: String) =
  if (label.contains("book", true) || label.contains("laptop", true)) Laptop else Desktop

@Composable
@NonRestartableComposable
internal fun ToolbarButton(glyph: Glyph, label: String, onClick: () -> Unit, enabled: Boolean = true) {
  Box(
    Modifier.size(FastGeometry.toolbarCircle).glassSurface(GlassStyle.Control, 22.dp)
      .clip(CircleShape).fastClickable(FastPressFeedback.Circle, enabled, onClick)
      .semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    val back = glyph === Glyphs.ChevronLeft
    Icon(glyph, if (enabled) Fast.colors.foreground else Fast.colors.foregroundTertiary,
      if (back) 28.dp else 20.dp, strokeWidth = if (back) 2.2f else 1.85f)
  }
}

@Composable
internal fun PageHeader(
  title: String, back: (() -> Unit)?, newThread: Boolean = false, backLabel: String = "Back",
  actions: @Composable RowScope.() -> Unit = {},
) {
  GlassBlurBand(GlassStyle.Control) { band ->
    BoxWithConstraints(
      band.fillMaxWidth().height(FastGeometry.threadHeader)
        .then(if (newThread) Modifier else Modifier.padding(bottom = 4.dp)),
      contentAlignment = Alignment.Center,
    ) {
      val size = if (newThread) (maxWidth.value * .046f).coerceIn(15f, 17f) else 17f
      Txt(title, FastDesign.threadTitle.copy(fontSize = size.sp, lineHeight = 22.sp,
        letterSpacing = (-.025f).em, textAlign = TextAlign.Center), Fast.colors.foreground,
        Modifier.padding(horizontal = if (newThread) 108.dp else 62.dp).semantics { heading() }, maxLines = 1)
      Row(Modifier.fillMaxWidth().padding(horizontal = if (newThread) 12.dp else 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) ToolbarButton(Glyphs.ChevronLeft, backLabel, back)
        Spacer(Modifier.weight(1f))
        actions()
      }
    }
  }
}

@Composable
internal fun SettingsPage(
  title: String?, back: (() -> Unit)?, surface: FastSurface = FastSurface.Settings,
  actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit,
) {
  FastDesign.Theme(surface, Fast.colors.isDark) {
    val source = rememberGlassBackdrop()
    Box(Modifier.fillMaxSize().background(Fast.colors.screen)
      .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
      Backdrop(source, background = Fast.colors.screen) {
        Column(Modifier.fillMaxSize().padding(top = if (title == null && back == null) 0.dp else FastGeometry.threadHeader), horizontalAlignment = Alignment.CenterHorizontally, content = content)
      }
      CompositionLocalProvider(LocalGlassBackdrop provides source) {
        if (title != null || back != null) PageHeader(title.orEmpty(), back, actions = actions)
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun SectionCard(
  modifier: Modifier = Modifier, header: String? = null, footer: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  SettingsCard(modifier, header, footer, content)
}

@Composable
@NonRestartableComposable
internal fun SectionDivider(inset: Dp = 14.dp) {
  SettingDivider(inset)
}

@Composable
@NonRestartableComposable
internal fun SectionRow(
  title: String, modifier: Modifier = Modifier, subtitle: String? = null, value: String? = null,
  leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
  SettingRow(title, modifier, subtitle, value, leading, trailing, onClick)
}

@Composable
@NonRestartableComposable
internal fun PillButton(
  label: String, tone: ButtonTone, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
) {
  val colors = Fast.colors
  val primary = tone == ButtonTone.Primary
  val ink = when (tone) {
    ButtonTone.Primary -> colors.screen
    ButtonTone.Secondary -> colors.foreground
    ButtonTone.Danger -> colors.dangerForeground
  }
  Box(modifier.heightIn(min = 48.dp).clip(CircleShape)
    .background(if (primary) colors.foreground else colors.choice)
    .fastClickable(if (primary) FastPressFeedback.Strong else FastPressFeedback.Row, enabled, onClick)
    .padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
    Txt(label, Fast.type.bodyMedium.copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
      if (enabled) ink else ink.copy(alpha = .45f))
  }
}
