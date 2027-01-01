package dev.deepu.fast.app.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.design.PressInput
import dev.deepu.fast.app.ui.Txt

private val switchMotion = FastMotion.spec<Float>(FastMotion.CONTROL)

@Composable
internal fun PreferenceSwitch(
  title: String,
  checked: Boolean,
  detail: String? = null,
  enabled: Boolean = true,
  onChange: (Boolean) -> Unit,
) {
  val colors = Fast.colors
  val type = Fast.type
  val progress = animateFloatAsState(if (checked) 1f else 0f, switchMotion, label = title)
  Row(
    Modifier.fillMaxWidth().heightIn(min = if (detail == null) 50.dp else FastGeometry.rowHeight)
      .alpha(if (enabled) 1f else Fast.motion.disabledAlpha)
      .then(PressInput)
      .toggleable(checked, interactionSource = null, indication = FastPress.Row, enabled = enabled, role = Role.Switch, onValueChange = onChange)
      .padding(horizontal = FastGeometry.rowPaddingHorizontal, vertical = FastGeometry.rowPaddingVertical),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Txt(title, type.body, colors.foreground)
      if (detail != null) Txt(detail, type.label, colors.foregroundMuted)
    }
    Canvas(Modifier.size(48.dp, 28.dp)) {
      val position = if (layoutDirection == LayoutDirection.Rtl) 1f - progress.value else progress.value
      drawRoundRect(lerp(colors.switchTrackOff, colors.switchTrackOn, progress.value), cornerRadius = CornerRadius(size.height / 2))
      drawCircle(colors.switchThumb, 11.dp.toPx(), Offset(14.dp.toPx() + position * 20.dp.toPx(), center.y))
    }
  }
}
