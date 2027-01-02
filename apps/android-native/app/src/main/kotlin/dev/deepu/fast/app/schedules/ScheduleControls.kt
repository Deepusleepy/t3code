package dev.deepu.fast.app.schedules

import dev.deepu.fast.app.ui.LocalConnectingHosts
import dev.deepu.fast.app.settings.DetailSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import dev.deepu.fast.app.ui.ValueField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.schedules.HostPage

@Composable
@NonRestartableComposable
internal fun Action(
  label: String,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  danger: Boolean = false,
  onClick: () -> Unit,
) {
  Pressable(onClick, modifier.sizeIn(minHeight = 48.dp, minWidth = 48.dp).clip(Fast.radius.buttonShape), enabled) {
    Txt(label, Fast.type.footnoteMedium, if (danger) Fast.colors.dangerForeground else Fast.colors.primaryText,
      Modifier.padding(horizontal = 8.dp))
  }
}

@Composable
@NonRestartableComposable
internal fun Segments(labels: List<String>, index: Int, choose: (Int) -> Unit) {
  Row(Modifier.fillMaxWidth().clip(Fast.radius.cardShape).background(Fast.colors.groupedCard).padding(4.dp)) {
    labels.forEachIndexed { i, text ->
      val active = i == index
      Pressable(
        { choose(i) }, Modifier.weight(1f).heightIn(min = 48.dp).clip(Fast.radius.buttonShape)
          .then(if (active) Modifier.background(Fast.colors.foreground) else Modifier)
          .semantics { selected = active },
      ) {
        Txt(text, Fast.type.footnoteMedium, if (active) Fast.colors.screen else Fast.colors.foreground)
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun Input(label: String, value: String, singleLine: Boolean = true, onChange: (String) -> Unit) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.foreground)
    ValueField(
      value, onChange,
      Modifier.fillMaxWidth().heightIn(min = if (singleLine) 48.dp else 84.dp)
        .border(1.dp, Fast.colors.border, Fast.radius.buttonShape).semantics { contentDescription = label }
        .padding(12.dp),
      maxLines = if (singleLine) 1 else 6,
      textStyle = Fast.type.body.copy(color = Fast.colors.foreground), cursorBrush = SolidColor(Fast.colors.primaryText),
    )
  }
}

@Composable
internal fun FormSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  DetailSheet(title, close) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      content()
    }
  }
}

@Composable
@NonRestartableComposable
internal fun Warning(message: String?) {
  if (message != null) Txt(message, Fast.type.footnote, Fast.colors.dangerForeground)
}

internal fun LazyListScope.hostStatus(pages: Collection<HostPage<*>>, empty: Boolean, fallback: String) {
  if (pages.any { it.loading }) item("loading", "loading") { SteppedShimmer("Refreshing…", Fast.type.footnoteMedium) }
  for (page in pages) {
    val message = page.problem ?: page.actionError ?: if (!page.host.online) "Offline" else null
    if (message != null) item("host/${page.host.owner}", "warning") {
      if (!page.host.online && page.host.owner.env in LocalConnectingHosts.current) {
        Txt(page.host.label + " · Connecting…", Fast.type.footnote, Fast.colors.foregroundMuted)
      } else Warning(page.host.label + " · " + message)
    }
  }
  if (empty && (pages.isEmpty() || pages.any { it.host.online }) && pages.none { it.loading || it.problem != null }) {
    item("empty", "empty") {
      Txt(if (pages.isEmpty()) "No hosts available" else fallback, Fast.type.body, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
    }
  }
}
