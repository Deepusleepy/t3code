package dev.deepu.fast.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.R
import dev.deepu.fast.app.theme.Fast

@Composable
@NonRestartableComposable
internal fun TerceBrand(version: String? = null, modifier: Modifier = Modifier) {
  val name = stringResource(R.string.product_name)
  val matches = Fast.colors.isDark == isSystemInDarkTheme()
  Row(modifier, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Image(
      painterResource(if (matches) R.drawable.terce_mark else R.drawable.terce_flat),
      contentDescription = name,
      modifier = Modifier.size(if (version == null) 46.dp else 40.dp),
      colorFilter = if (matches) null else ColorFilter.tint(Fast.colors.foreground),
    )
    Column {
      Txt(name, Fast.type.footnoteBold, Fast.colors.foregroundMuted, Modifier.clearAndSetSemantics {})
      if (version != null) Txt(version, Fast.type.footnote, Fast.colors.foregroundMuted)
    }
  }
}
