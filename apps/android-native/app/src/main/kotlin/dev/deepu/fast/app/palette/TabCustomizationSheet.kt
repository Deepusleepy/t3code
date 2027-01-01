package dev.deepu.fast.app.palette

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.labs.LocalFastLabs
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*

@Composable
internal fun TabCustomizationSheet(visible: Boolean, prefs: TabLayoutPrefs, onDismissRequest: () -> Unit) {
  FastSheet(visible, onDismissRequest) {
    Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt("Customize tabs", Fast.type.headlineBold, Fast.colors.foreground, Modifier.weight(1f))
      IconButton(Glyphs.Close, "Close tab editor", onDismissRequest)
    }
    if (!prefs.loaded) return@FastSheet
    val inboxEnabled = LocalFastLabs.current.inboxEnabled
    val layout = prefs.layout.available(inboxEnabled)
    Column(
      Modifier.verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      GroupedCard(header = "Tab bar · ${layout.visible.size} of ${TabLayout.Capacity}") {
        layout.visible.forEachIndexed { index, tab ->
          key(tab) {
            if (index > 0) GroupedDivider()
            TabRow(tab, prefs, layout) {
              IconButton(Glyphs.ChevronUp, "Move ${tab.name} up", { prefs.move(tab, true, inboxEnabled) }, enabled = index > 0)
              IconButton(Glyphs.ChevronDown, "Move ${tab.name} down", { prefs.move(tab, false, inboxEnabled) }, enabled = index < layout.visible.lastIndex)
            }
          }
        }
      }
      val full = layout.visible.size == TabLayout.Capacity
      GroupedCard(
        header = "More destinations",
        footer = if (full) "Hide a tab to make room. Hidden tabs stay available in Settings."
          else "Hidden tabs stay available in Settings.",
      ) {
        layout.moreDestinations.forEachIndexed { index, tab ->
          key(tab) {
            if (index > 0) GroupedDivider()
            TabRow(tab, prefs, layout)
          }
        }
      }
      FastButton("Reset to default", ButtonTone.Secondary, prefs::reset, Modifier.fillMaxWidth().heightIn(min = 48.dp))
    }
  }
}

@Composable
private fun TabRow(tab: TabDestination, prefs: TabLayoutPrefs, layout: TabLayout, actions: @Composable RowScope.() -> Unit = {}) {
  val inboxEnabled = LocalFastLabs.current.inboxEnabled
  Row(
    Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(tab.name, Fast.type.bodyMedium, Fast.colors.foreground, Modifier.weight(1f))
    actions()
    FastSwitch(
      tab in layout.visible, { prefs.setVisible(tab, it, inboxEnabled) },
      Modifier.semantics { contentDescription = "Show ${tab.name} in tab bar" },
      enabled = layout.canToggle(tab),
    )
  }
}

@Composable
internal fun MoreDestinations(layout: TabLayout, onOpen: (TabDestination) -> Unit) {
  if (layout.moreDestinations.isEmpty()) return
  GroupedCard(header = "More destinations") {
    layout.moreDestinations.forEachIndexed { index, tab ->
      if (index > 0) GroupedDivider()
      GroupedRow(tab.name, onClick = { onOpen(tab) })
    }
  }
}
